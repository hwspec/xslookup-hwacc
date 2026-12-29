// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import garageworks._
import garageworks.AxiLiteResp._
import garageworks.AxiModuleParamsHelper._
import upickle.default._

import chisel3._
import chisel3.util._

/*
 * AXI-Lite wrapper around XSPipelineSystolic -- the fully-pipelined,
 * 1-input/cycle multi-nuclide XS lookup pipeline. Same register map as
 * XSKernelAXI (const/git-hash id regs, soft reset, inQ/outQ push/pop +
 * start-feed, fillDensity_w/fillGrid_w/fillXsData_w load regions with the
 * identical flattened-offset decode scheme), since XSPipelineSystolic
 * exposes the same external load-port shape as XSPipeline. No useCAM flag
 * here: XSPipelineSystolic's per-nuclide stages require CAMSearch (see that
 * module's own doc comment), so there's no second search engine to select.
 *
 * Throughput note: XSPipelineSystolic itself can accept a new particle and
 * emit a finished result every single cycle (see its own doc comment and
 * XSPipelineSystolicSpec) -- that part of this design was never the
 * bottleneck. What *this* wrapper adds is a `resultQ` FIFO of pending
 * `Vec(n_xs)` result vectors (depth `q_len`, same as `inQ`) sitting between
 * `dut.io.out` and the word-at-a-time `outQ` drain: `dut.io.out.valid`
 * enqueues into `resultQ` unconditionally (XSPipelineSystolic has no
 * backpressure -- `io.out.valid` is a fixed-latency pulse independent of
 * `io.out.ready` -- so capturing every one of them, not just the first
 * before the previous finishes draining, is what makes burst feeding safe).
 * That decouples "the dut produced a result" from "a word of it has been
 * drained into outQ", so a whole burst can be pushed back-to-back (many
 * `pushInQ_w` writes, then one `startFeed_w` -- the hardware already
 * auto-feeds `inQ` to the dut at full rate once armed, no change needed
 * there) without any result being dropped, even though draining `n_xs`
 * words into a 1-word-wide `outQ` still takes `n_xs` cycles per particle on
 * average once `resultQ` itself is kept busy draining. `inQ`/`resultQ` can
 * each hold `q_len` particles, but with the "push all, poll until every
 * word is ready, then drain all" host usage pattern this repo's tests use,
 * `outQ` -- which must hold every pushed particle's full `n_xs`-word result
 * simultaneously under that pattern -- is the binding constraint: max burst
 * size is `q_len / n_xs`, not `q_len` (see `q_len`'s own comment above for
 * the actual number at the current default). Interleaving draining instead
 * (popping as results appear, rather than waiting for the full count) would
 * decouple `outQ`'s needed depth from total burst size, but isn't what the
 * current host-side test code does. A burst larger than `q_len / n_xs`
 * particles, or indefinitely sustained (not bursty) 1/cycle throughput,
 * would still overflow -- that's a physical limit of draining `n_xs`
 * result words through one 32-bit
 * AXI-Lite register, not fixable by deeper buffering alone; see
 * docs/design-space.md for that larger discussion. This wrapper also still
 * supports the original one-particle-at-a-time usage pattern (push, poll,
 * pop, repeat) -- it is just no longer the *only* safe pattern.
 *
 * elapsedCycles_r: measuring real achieved latency/throughput on actual FPGA
 * hardware needs care. A naive free-running cycle counter, read once before
 * and once after a push/poll/pop sequence, measures the AXI-Lite round trip
 * (host/PCIe/driver latency per register access), not the DUT -- on a real
 * board this was observed to be ~240x the equivalent cocotb/Verilator number
 * (tens of thousands of cycles per particle vs. tens), because every
 * `readWord`/`writeWord` is a real round trip, unlike in simulation where
 * it's free. elapsedCycles_r instead measures only from the DUT's own
 * perspective: it (re-)arms on every startFeed_w write, counts cycles while
 * armed, and freezes -- stops incrementing -- the instant every particle fed
 * since that arm has both been accepted by and produced a result from
 * `dut` (tracked via `dut.io.in`/`dut.io.out`'s own valid/ready signals, not
 * via software polling). Any AXI-Lite traffic that happens afterwards (e.g.
 * polling outQCnt_r, popping results) is invisible to it. With the current
 * single-outstanding-particle usage pattern, this measures one particle's
 * real pipeline latency per startFeed_w call.
 */
case class XSKernelSystolicAXIParams( // Note: do not put default value here
                                      soft_reset_rw: Long,
                                      const1_r: Long, const2_r: Long,
                                      inQCnt_r: Long,
                                      pushInQ_w: Long,
                                      outQCnt_r: Long,
                                      popOutQ_r: Long,
                                      startFeed_w: Long,
                                      elapsedCycles_r: Long,
                                      fillDensity_w: Long,
                                      fillGrid_w: Long,
                                      fillXsData_w: Long,
                                      const1: Long, const2: Long,
                                      reset_cycles: Int,
                                      n_nuclides: Int,
                                      n_gridpoints: Int,
                                      n_xs: Int,
                                      q_len: Int,
                                    ) extends AxiModuleParams with AxiModuleDefParams
{
  val moduleName = "XSPipelineSystolic"
}

object XSKernelSystolicAXIParams {
  implicit val rw: ReadWriter[XSKernelSystolicAXIParams] = macroRW

  def default(const1: Long, const2: Long): XSKernelSystolicAXIParams =
    new XSKernelSystolicAXIParams(
      soft_reset_rw = 0x0, const1_r = 0x10, const2_r = 0x14,
      inQCnt_r = 0x20,
      pushInQ_w = 0x30,
      outQCnt_r = 0x40,
      popOutQ_r = 0x50,
      startFeed_w = 0x60,
      elapsedCycles_r = 0x70,
      fillDensity_w = 0x1000,
      fillGrid_w = 0x2000,
      fillXsData_w = 0x8000,
      const1 = const1, const2 = const2, reset_cycles = 8,
      n_nuclides = 6,
      n_gridpoints = 225,
      n_xs = 5,
      // Shared depth for inQ/resultQ/outQ (see this module's own doc comment
      // on resultQ). With the "push N, poll until N*n_xs words are ready,
      // then drain all N*n_xs" host pattern (unchanged, still used by
      // XSKernelSystolicAXISpec and gwtests/tb_xs.py), outQ -- not inQ/
      // resultQ -- is the binding constraint on max burst size, since it
      // must hold every pushed particle's full n_xs-word result
      // simultaneously: max burst N_max = q_len / n_xs, ~51 particles/burst
      // at the current default n_xs=5. Briefly bumped to 4096 (~819
      // particles/burst) to demonstrate larger bursts; reverted back to 256
      // -- that experiment found the deeper buffers cost ~16x more BRAM for
      // negligible real benefit (resource usage and clkout1_primitive timing
      // both moved only marginally, see docs/results.md), and the unrelated
      // real-hardware build failure under investigation at the time made it
      // worth reducing variables rather than keeping an unproven change in
      // place.
      q_len = 256,
    )
}

class XSKernelSystolicAXI(p: XSKernelSystolicAXIParams, debugprint: Boolean = false)
  extends chisel3.Module with HasAxiLite32IO {

  val bw: Int = 32

  override val S = IO(new AxiLite32IO())

  // 32-bit free-running cycle counter (since this module's own hardware
  // reset, not soft_reset_rw), used only for `debugprint` printf timestamps
  // below. NOT exposed over AXI: reading it before/after a host-driven
  // push/poll/pop sequence measures AXI-Lite round-trip latency, not the
  // DUT's own cycles -- see elapsedCycles_r below for the register that
  // actually answers "how many cycles did the DUT take".
  val cyclesReg = RegInit(0.U(32.W))
  cyclesReg := cyclesReg + 1.U
  val cycles = cyclesReg

  // soft reset handling logic for dut
  val softResetReg = RegInit(false.B)
  val softResetDoneReg = RegInit(false.B)
  val resetCounterReg = RegInit(0.U(log2Ceil(p.reset_cycles).W))
  when(resetCounterReg > 0.U) {
    resetCounterReg := resetCounterReg - 1.U
  }.otherwise {
    softResetReg := false.B
    softResetDoneReg := true.B
  }
  val combinedReset = (softResetReg || reset.asBool)

  val (dut, inQ, outQ, inEnableReg, elapsedCyclesReg, measuredAcceptedReg, measuredCompletedReg, measuringReg) =
    withReset(combinedReset) {
    val dut = withReset(combinedReset) {
      Module(new XSPipelineSystolic(
        n_nuclides = p.n_nuclides, n_gridpoints = p.n_gridpoints, n_xs = p.n_xs,
        debugprint = debugprint))
    }
    dut.io.in.bits := 0.U
    dut.io.in.valid := false.B
    dut.io.out.ready := false.B
    dut.io.we_density := false.B
    dut.io.addr_density := 0.U
    dut.io.data_density := 0.U
    dut.io.we_grid := false.B
    dut.io.nuclide_grid := 0.U
    dut.io.addr_grid := 0.U
    dut.io.data_grid := 0.U
    dut.io.we_xsdata := false.B
    dut.io.nuclide_xsdata := 0.U
    dut.io.waddr_xsdata_gridpoint := 0.U
    dut.io.waddr_xsdata_channel := 0.U
    dut.io.wdata_xsdata := 0.U

    // test vector queues
    val inQ = Module(new Queue(UInt(bw.W), p.q_len))
    val outQ = Module(new Queue(UInt(bw.W), p.q_len))
    inQ.io.enq.bits := 0.U
    inQ.io.enq.valid := false.B
    inQ.io.deq.ready := false.B
    outQ.io.enq.bits := 0.U
    outQ.io.enq.valid := false.B
    outQ.io.deq.ready := false.B

    val inEnableReg = RegInit(false.B)

    dut.io.in.bits := inQ.io.deq.bits
    dut.io.in.valid := inQ.io.deq.valid && inEnableReg
    inQ.io.deq.ready := dut.io.in.ready && inEnableReg

    when(inQ.io.count === 0.U && inEnableReg) {
      inEnableReg := false.B
      if (debugprint) printf("%d : inQ gets empty; stop feeding\n", cycles)
    }

    // ---- elapsedCycles_r: hardware-only elapsed-cycle measurement ----------
    // Driven entirely by the DUT's own in/out fire signals, not by when
    // software happens to poll it -- unlike a plain free-running counter
    // read before/after over AXI-Lite (tried first; see git history), this
    // cannot be contaminated by host/PCIe round-trip latency from the
    // intervening outQCnt_r/popOutQ_r polling, because it stops counting
    // the moment the DUT itself finishes, before software even notices.
    //
    // Re-armed on every startFeed_w write (see the write path below):
    // starts at 0 and increments every cycle while `measuringReg` is set,
    // counts each particle accepted (dut.io.in fires) and completed
    // (dut.io.out.valid fires) since that arm, and freezes (stops
    // incrementing) once inEnableReg has gone low (host has nothing left
    // queued for this feed) and every accepted particle has also completed.
    // With the current one-particle-at-a-time usage pattern (see this
    // module's own doc comment), that means one measurement window per
    // particle, so elapsedCycles_r after a particle finishes reports that
    // single particle's real pipeline latency (expected: n_nuclides *
    // XSNuclideLookupPipelined.totalLatency cycles) -- not an AXI-Lite round
    // trip. Edge case, not hit by this usage pattern: if a startFeed_w
    // arms the counter while inQ is already empty (nothing to feed),
    // `measuredAcceptedReg` stays 0 and the `=/= 0.U` guard below prevents a
    // spurious immediate freeze, so the counter free-runs until the next
    // startFeed_w re-arms it.
    val elapsedCyclesReg = RegInit(0.U(32.W))
    val measuredAcceptedReg = RegInit(0.U(32.W))
    val measuredCompletedReg = RegInit(0.U(32.W))
    val measuringReg = RegInit(false.B)

    val dutInFire = dut.io.in.valid && dut.io.in.ready
    when(measuringReg) {
      elapsedCyclesReg := elapsedCyclesReg + 1.U
      when(dutInFire) {
        measuredAcceptedReg := measuredAcceptedReg + 1.U
      }
      when(dut.io.out.valid) {
        measuredCompletedReg := measuredCompletedReg + 1.U
      }
      // dutInFire can only be true while inEnableReg is true (dut.io.in.valid
      // is gated by it), so "!inEnableReg" here already implies no particle
      // is being accepted this cycle -- compare against the *next* accepted/
      // completed counts (computed combinationally above) so a completion
      // landing on this very cycle freezes immediately, instead of one
      // cycle late from comparing stale pre-increment register values.
      val acceptedNext = measuredAcceptedReg + Mux(dutInFire, 1.U, 0.U)
      val completedNext = measuredCompletedReg + Mux(dut.io.out.valid, 1.U, 0.U)
      when(!inEnableReg && (acceptedNext =/= 0.U) && (completedNext === acceptedNext)) {
        measuringReg := false.B
      }
    }

    // resultQ: a FIFO of pending Vec(n_xs) result vectors, depth q_len (same
    // as inQ) -- see this module's own doc comment above for why this
    // exists (it's what makes burst feeding, not just one-at-a-time, safe).
    // Every dut.io.out.valid fire enqueues unconditionally: XSPipelineSystolic
    // has no backpressure, so capturing every completion here -- not just
    // the first one before the previous finishes draining -- is what
    // prevents a burst's later results from being silently dropped.
    val resultQ = Module(new Queue(Vec(p.n_xs, UInt(bw.W)), p.q_len))
    resultQ.io.enq.valid := dut.io.out.valid
    resultQ.io.enq.bits := dut.io.out.bits
    dut.io.out.ready := resultQ.io.enq.ready // vestigial: XSPipelineSystolic ignores it
    if (debugprint) {
      when(dut.io.out.valid && !resultQ.io.enq.ready) {
        printf("%d: resultQ overflow -- a particle result was just dropped " +
          "(burst exceeded q_len=%d particles)\n", cycles, p.q_len.U)
      }
    }

    // drain one queued result's Vec(n_xs) words into outQ, one word per
    // cycle (a Queue can only accept one enqueue per cycle) -- unchanged
    // from before, just now fed from resultQ instead of directly from
    // dut.io.out, so a second (or third, ...) completed result queues up
    // behind this one instead of overwriting/dropping it.
    val resultCaptureReg = Reg(Vec(p.n_xs, UInt(bw.W)))
    val drainIdxReg = RegInit(0.U(log2Ceil(p.n_xs + 1).W))
    val drainingReg = RegInit(false.B)

    resultQ.io.deq.ready := !drainingReg

    when(!drainingReg && resultQ.io.deq.valid) {
      resultCaptureReg := resultQ.io.deq.bits
      drainIdxReg := 0.U
      drainingReg := true.B
      if (debugprint) printf("%d: particle result dequeued from resultQ, draining\n", cycles)
    }.elsewhen(drainingReg) {
      outQ.io.enq.valid := true.B
      outQ.io.enq.bits := resultCaptureReg(drainIdxReg)
      when(outQ.io.enq.ready) {
        drainIdxReg := drainIdxReg + 1.U
        when(drainIdxReg === (p.n_xs - 1).U) {
          drainingReg := false.B
        }
      }
    }

    (dut, inQ, outQ, inEnableReg, elapsedCyclesReg, measuredAcceptedReg, measuredCompletedReg, measuringReg)
  }

  // -----------------------------
  // AXI-lite regs
  // -----------------------------
  val awHoldValidReg = RegInit(false.B)
  val awHoldAddrReg = Reg(UInt(bw.W))
  val wHoldValidReg = RegInit(false.B)
  val wHoldDataReg = Reg(UInt(32.W))
  val wHoldStrbReg = Reg(UInt(4.W))

  val bvalidReg = RegInit(false.B)
  val brespReg = RegInit(0.U(2.W))

  S.AXI.awready := !awHoldValidReg && !bvalidReg
  S.AXI.wready := !wHoldValidReg && !bvalidReg
  val awFire = S.AXI.awvalid && S.AXI.awready
  val wFire = S.AXI.wvalid && S.AXI.wready
  when(awFire) {
    awHoldValidReg := true.B;
    awHoldAddrReg := S.AXI.awaddr(19, 0) // in case MMIO range is 1MB
  }
  when(wFire) {
    wHoldValidReg := true.B
    wHoldDataReg := S.AXI.wdata
    wHoldStrbReg := S.AXI.wstrb
  }

  val doWrite = awHoldValidReg && wHoldValidReg && !bvalidReg

  val perNuclideXsWords = p.n_gridpoints * p.n_xs

  when(doWrite) {
    val a = awHoldAddrReg
    val fullWrite = (wHoldStrbReg === "b1111".U)

    val bresp = WireDefault(OKAY.U)

    when(!fullWrite) { // support full write only for this example
      bresp := SLVERR.U
    }.elsewhen(a === p.soft_reset_rw.U) {
      softResetReg := true.B
      resetCounterReg := p.reset_cycles.U
      softResetDoneReg := false.B
      bresp := OKAY.U
    }.elsewhen(a === p.pushInQ_w.U) {
      // XXX: not complete because inQ's ready is not checked
      inQ.io.enq.valid := true.B
      inQ.io.enq.bits := wHoldDataReg
      if (debugprint) printf("%d: pushInQ %x\n", cycles, wHoldDataReg)
    }.elsewhen(a === p.startFeed_w.U) {
      inEnableReg := true.B
      // (re-)arm the elapsedCycles_r measurement window -- see its own
      // comment above for why this is tied to startFeed_w rather than a
      // separate trigger.
      elapsedCyclesReg := 0.U
      measuredAcceptedReg := 0.U
      measuredCompletedReg := 0.U
      measuringReg := true.B
      if (debugprint) printf("%d: start feeding\n", cycles)
    }.elsewhen(a >= p.fillDensity_w.U && a < (p.fillDensity_w + p.n_nuclides * 4).U) {
      val offset = (a - p.fillDensity_w.U) >> 2.U
      dut.io.we_density := true.B
      dut.io.addr_density := offset
      dut.io.data_density := wHoldDataReg
      if (debugprint) printf("%d: fillDensity nuclide=%d data=%x\n", cycles, offset, wHoldDataReg)
    }.elsewhen(a >= p.fillGrid_w.U && a < (p.fillGrid_w + p.n_nuclides * p.n_gridpoints * 4).U) {
      val offset = (a - p.fillGrid_w.U) >> 2.U
      val nuclide = offset / p.n_gridpoints.U
      val gridpoint = offset % p.n_gridpoints.U
      dut.io.we_grid := true.B
      dut.io.nuclide_grid := nuclide
      dut.io.addr_grid := gridpoint
      dut.io.data_grid := wHoldDataReg
      if (debugprint) printf("%d: fillGrid nuclide=%d gridpoint=%d data=%x\n", cycles, nuclide, gridpoint, wHoldDataReg)
    }.elsewhen(a >= p.fillXsData_w.U && a < (p.fillXsData_w + p.n_nuclides * perNuclideXsWords * 4).U) {
      val offset = (a - p.fillXsData_w.U) >> 2.U
      val nuclide = offset / perNuclideXsWords.U
      val withinNuclide = offset % perNuclideXsWords.U
      val gridpoint = withinNuclide / p.n_xs.U
      val channel = withinNuclide % p.n_xs.U
      dut.io.we_xsdata := true.B
      dut.io.nuclide_xsdata := nuclide
      dut.io.waddr_xsdata_gridpoint := gridpoint
      dut.io.waddr_xsdata_channel := channel
      dut.io.wdata_xsdata := wHoldDataReg
      if (debugprint) printf("%d: fillXsData nuclide=%d gridpoint=%d channel=%d data=%x\n",
        cycles, nuclide, gridpoint, channel, wHoldDataReg)
    }.otherwise {
      bresp := AxiLiteResp.SLVERR.U
    }
    brespReg := bresp
    bvalidReg := true.B
    awHoldValidReg := false.B
    wHoldValidReg := false.B
  }

  when(bvalidReg && S.AXI.bready) {
    bvalidReg := false.B
  }
  S.AXI.bvalid := bvalidReg
  S.AXI.bresp := brespReg

  // -----------------------------
  // Read path: AR -> R
  // -----------------------------
  val rdataReg = Reg(UInt(32.W))
  val rrespReg = RegInit(0.U(2.W))

  object RState extends ChiselEnum {
    val READY2READ, COMPLETED = Value
  }

  val rstateReg = RegInit(RState.READY2READ)

  S.AXI.arready := rstateReg === RState.READY2READ
  S.AXI.rvalid := rstateReg === RState.COMPLETED
  S.AXI.rdata := rdataReg
  S.AXI.rresp := rrespReg

  val arFire = S.AXI.arvalid && S.AXI.arready

  when(arFire) {
    if (debugprint) printf("%d: arFire: %x\n", cycles, S.AXI.araddr)
    val araddr = S.AXI.araddr(19, 0) // 1MB range
    rrespReg := OKAY.U

    val rstate = WireDefault(RState.READY2READ)

    when(araddr === p.const1_r.U) {
      rdataReg := p.const1.U
      rstate := RState.COMPLETED
    }.elsewhen(araddr === p.const2_r.U) {
      rdataReg := p.const2.U
      rstate := RState.COMPLETED
    }.elsewhen(araddr === p.soft_reset_rw.U) {
      rdataReg := softResetDoneReg
      rstate := RState.COMPLETED
    }.elsewhen(araddr === p.inQCnt_r.U) {
      rdataReg := inQ.io.count
      rstate := RState.COMPLETED
    }.elsewhen(araddr === p.outQCnt_r.U) {
      rdataReg := outQ.io.count
      rstate := RState.COMPLETED
    }.elsewhen(araddr === p.popOutQ_r.U) {
      outQ.io.deq.ready := true.B
      rdataReg := outQ.io.deq.bits
      rstate := RState.COMPLETED
      if (debugprint) printf("%d: pop outQ: data=%x valid=%d\n", cycles,
        outQ.io.deq.bits, outQ.io.deq.valid)
    }.elsewhen(araddr === p.elapsedCycles_r.U) {
      rdataReg := elapsedCyclesReg
      rstate := RState.COMPLETED
    }.otherwise {
      if (debugprint) printf("%d: bad read req %d\n", cycles, araddr)
      // rrespReg := SLVERR.U // with this, the host can only read 0xffffffff for any addresses on AVED
      rdataReg := 0xbad00000L.U | S.AXI.araddr(31, 0)
      rstate := RState.COMPLETED
    }
    rstateReg := rstate
  }

  when(rstateReg === RState.COMPLETED && S.AXI.rready) {
    rstateReg := RState.READY2READ
  }
}

object XSKernelSystolicAXI extends App {
  val const1: Long = 0x58534b53L // module id "XSKS"
  val const2: Long = getGitHash

  val p = checkParamEnv(
    XSKernelSystolicAXIParams.default(const1 = const1, const2 = const2),
    "XSKERNELSYSTOLIC_MODULE_PARAMS")

  EmitVerilog.generate(new XSKernelSystolicAXI(p, debugprint = true), p)
}
