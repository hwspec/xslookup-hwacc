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
 * AXI-Lite wrapper around XSNuclideLookup -- the single-nuclide lookup
 * pipeline, not the (not yet built) multi-nuclide XSPipeline. Mirrors
 * XSAXI.scala's register-map conventions: const/git-hash id regs, soft
 * reset, inQ/outQ push/pop + start-feed trigger for particle energies.
 *
 * Differences from XSAXI:
 * - A particle result is n_xs words (a macro_xs vector), not one word, so
 *   each dut.io.out firing gets drained into outQ one word per cycle
 *   (drainingReg/drainIdxReg below) rather than enqueued in a single cycle.
 * - density_rw is a plain read/write register (XSNuclideLookupAXI's own
 *   state, not read through any submodule), since there's only one nuclide.
 * - fillGrid_w/fillXsData_w are write-only: BinarySearch has no read-back
 *   mechanism at all (so a generic read-back port on XSNuclideLookup can't
 *   be supported for both useCAM settings), and XSChannelData's read ports
 *   are already driven internally by XSNuclideLookup's own FSM, not free
 *   for external arbitrary-address readback.
 */
case class XSNuclideLookupAXIParams( // Note: do not put default value here
                                     soft_reset_rw: Long,
                                     const1_r: Long, const2_r: Long,
                                     density_rw: Long,
                                     inQCnt_r: Long,
                                     pushInQ_w: Long,
                                     outQCnt_r: Long,
                                     popOutQ_r: Long,
                                     startFeed_w: Long,
                                     fillGrid_w: Long,
                                     fillXsData_w: Long,
                                     const1: Long, const2: Long,
                                     reset_cycles: Int,
                                     n_gridpoints: Int,
                                     n_xs: Int,
                                     useCAM: Boolean,
                                     q_len: Int,
                                   ) extends AxiModuleParams with AxiModuleDefParams
{
  val moduleName = "XSNuclideLookup"
}

object XSNuclideLookupAXIParams {
  implicit val rw: ReadWriter[XSNuclideLookupAXIParams] = macroRW

  def default(const1: Long, const2: Long): XSNuclideLookupAXIParams =
    new XSNuclideLookupAXIParams(
      soft_reset_rw = 0x0, const1_r = 0x10, const2_r = 0x14,
      density_rw = 0x18,
      inQCnt_r = 0x20,
      pushInQ_w = 0x30,
      outQCnt_r = 0x40,
      popOutQ_r = 0x50,
      startFeed_w = 0x60,
      fillGrid_w = 0x1000,
      fillXsData_w = 0x2000,
      const1 = const1, const2 = const2, reset_cycles = 8,
      n_gridpoints = 225,
      n_xs = 5,
      useCAM = true,
      q_len = 256,
    )
}

class XSNuclideLookupAXI(p: XSNuclideLookupAXIParams, debugprint: Boolean = false)
  extends chisel3.Module with HasAxiLite32IO {

  val bw: Int = 32

  override val S = IO(new AxiLite32IO())

  val (cycles, wrap) = Counter(true.B, 1 << 16)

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

  val (dut, inQ, outQ, inEnableReg, densityReg) = withReset(combinedReset) {
    val dut = withReset(combinedReset) {
      Module(new XSNuclideLookup(
        n_gridpoints = p.n_gridpoints, n_xs = p.n_xs,
        useCAM = p.useCAM, debugprint = debugprint))
    }
    dut.io.in.bits := 0.U
    dut.io.in.valid := false.B
    dut.io.out.ready := false.B
    dut.io.we_grid := false.B
    dut.io.addr_grid := 0.U
    dut.io.data_grid := 0.U
    dut.io.we_xsdata := false.B
    dut.io.waddr_xsdata_gridpoint := 0.U
    dut.io.waddr_xsdata_channel := 0.U
    dut.io.wdata_xsdata := 0.U

    val densityReg = RegInit(0.U(bw.W))
    dut.io.density := densityReg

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
    // per cycle (a Queue can only accept one enqueue per cycle).
    val resultCaptureReg = Reg(Vec(p.n_xs, UInt(bw.W)))
    val drainIdxReg = RegInit(0.U(log2Ceil(p.n_xs + 1).W))
    val drainingReg = RegInit(false.B)

    dut.io.out.ready := !drainingReg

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

    (dut, inQ, outQ, inEnableReg, densityReg)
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
    }.elsewhen(a === p.density_rw.U) {
      densityReg := wHoldDataReg
      if (debugprint) printf("%d: set density=%x\n", cycles, wHoldDataReg)
    }.elsewhen(a === p.pushInQ_w.U) {
      // XXX: not complete because inQ's ready is not checked
      inQ.io.enq.valid := true.B
      inQ.io.enq.bits := wHoldDataReg
      if (debugprint) printf("%d: pushInQ %x\n", cycles, wHoldDataReg)
    }.elsewhen(a === p.startFeed_w.U) {
      inEnableReg := true.B
      if (debugprint) printf("%d: start feeding\n", cycles)
    }.elsewhen(a >= p.fillGrid_w.U && a < (p.fillGrid_w + p.n_gridpoints * 4).U) {
      val offset = (a - p.fillGrid_w.U) >> 2.U
      dut.io.we_grid := true.B
      dut.io.addr_grid := offset
      dut.io.data_grid := wHoldDataReg
      if (debugprint) printf("%d: fillGrid offset=%d data=%x\n", cycles, offset, wHoldDataReg)
    }.elsewhen(a >= p.fillXsData_w.U && a < (p.fillXsData_w + p.n_gridpoints * p.n_xs * 4).U) {
      val offset = (a - p.fillXsData_w.U) >> 2.U
      dut.io.we_xsdata := true.B
      dut.io.waddr_xsdata_gridpoint := offset / p.n_xs.U
      dut.io.waddr_xsdata_channel := offset % p.n_xs.U
      dut.io.wdata_xsdata := wHoldDataReg
      if (debugprint) printf("%d: fillXsData offset=%d data=%x\n", cycles, offset, wHoldDataReg)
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
    }.elsewhen(araddr === p.density_rw.U) {
      rdataReg := densityReg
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

object XSNuclideLookupAXI extends App {
  val const1: Long = 0x58534e4cL // module id "XSNL"
  val const2: Long = getGitHash

  val p = checkParamEnv(
    XSNuclideLookupAXIParams.default(const1 = const1, const2 = const2),
    "XSNUCLIDE_MODULE_PARAMS")

  EmitVerilog.generate(new XSNuclideLookupAXI(p, debugprint = true), p)
}
