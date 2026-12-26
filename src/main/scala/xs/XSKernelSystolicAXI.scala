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
 * XSPipelineSystolicSpec), but *this* register-map, like XSKernelAXI's,
 * only tests it one particle at a time -- push one energy, poll until its
 * n_xs-word result is fully drained into outQ, then push the next. That is
 * a limitation of driving one word at a time over AXI-Lite + polling from
 * software, not of the underlying hardware; the hardware's actual 1/cycle
 * throughput is what XSPipelineSystolicSpec verifies directly. This also
 * matters structurally: XSPipelineSystolic (like XSNuclideLookupPipelined)
 * has no backpressure -- `io.out.valid` is a fixed-latency pulse
 * independent of `io.out.ready`, so a result arriving while this wrapper is
 * still draining a previous one into outQ would simply be lost. The
 * single-outstanding-particle usage pattern above avoids that; it is not
 * safe to push a second particle before the first one's result has been
 * fully popped via popOutQ_r.
 */
case class XSKernelSystolicAXIParams( // Note: do not put default value here
                                      soft_reset_rw: Long,
                                      const1_r: Long, const2_r: Long,
                                      inQCnt_r: Long,
                                      pushInQ_w: Long,
                                      outQCnt_r: Long,
                                      popOutQ_r: Long,
                                      startFeed_w: Long,
                                      cycleCount_r: Long,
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
      cycleCount_r = 0x70,
      fillDensity_w = 0x1000,
      fillGrid_w = 0x2000,
      fillXsData_w = 0x8000,
      const1 = const1, const2 = const2, reset_cycles = 8,
      n_nuclides = 6,
      n_gridpoints = 225,
      n_xs = 5,
      q_len = 256,
    )
}

class XSKernelSystolicAXI(p: XSKernelSystolicAXIParams, debugprint: Boolean = false)
  extends chisel3.Module with HasAxiLite32IO {

  val bw: Int = 32

  override val S = IO(new AxiLite32IO())

  // 32-bit free-running cycle counter (since this module's own hardware
  // reset, not soft_reset_rw) -- also used for every `debugprint` printf
  // timestamp below. Exposed read-only at cycleCount_r so software can read
  // it immediately before pushing the first particle of a batch and again
  // immediately after the last result is drained, then subtract, to get an
  // actual measured cycles/particle (throughput) number from real hardware.
  // `debugprint`'s printf timestamps are simulation-only and don't exist on
  // real silicon, so this register is the only way to get this on FPGA.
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

  val (dut, inQ, outQ, inEnableReg) = withReset(combinedReset) {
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

    // drain one completed particle's Vec(n_xs) result into outQ, one word
    // per cycle (a Queue can only accept one enqueue per cycle). Always
    // capture on io.out.valid, regardless of drainingReg -- XSPipelineSystolic
    // has no backpressure (see module doc above), so this wrapper's
    // single-outstanding-particle usage pattern, not this capture logic, is
    // what keeps results from being dropped.
    val resultCaptureReg = Reg(Vec(p.n_xs, UInt(bw.W)))
    val drainIdxReg = RegInit(0.U(log2Ceil(p.n_xs + 1).W))
    val drainingReg = RegInit(false.B)

    dut.io.out.ready := !drainingReg // vestigial: XSPipelineSystolic ignores it

    when(!drainingReg && dut.io.out.valid) {
      resultCaptureReg := dut.io.out.bits
      drainIdxReg := 0.U
      drainingReg := true.B
      if (debugprint) printf("%d: particle result captured, draining\n", cycles)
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

    (dut, inQ, outQ, inEnableReg)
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
    }.elsewhen(araddr === p.cycleCount_r.U) {
      rdataReg := cycles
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
