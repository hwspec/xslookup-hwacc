// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog
import rial.arith._
import rial.util.PipelineStageConfig

/*
 * Pipelined interpolate + accumulate for one reaction channel:
 *
 *   xs_interp = xs_higher - f * (xs_higher - xs_lower)
 *   accOut    = accIn + density * xs_interp
 *
 * 5-stage pipeline, one rial FP op (AddFPGeneric/MultFPGeneric, each
 * combinational) per stage, with a register between every stage -- same
 * style as Interpolation.scala. This keeps the combinational critical path
 * to a single FP op rather than chaining all 5 together, which is what
 * actually determines fMax (not which module "owns" a register). Fixed
 * 5-cycle latency, 1-input/cycle throughput.
 *
 * No internal per-channel state: the running total is streamed in
 * (`accIn`) and the updated total streamed out (`accOut`) 5 cycles later.
 * The caller (XSPipeline) owns the actual per-channel accumulator
 * registers and is responsible for feeding/capturing them -- this module
 * is a stateless, reusable pipelined ALU, not tied to a specific number of
 * reaction channels.
 *
 * Every side-input (f, xs_higher, density, accIn) that merges with a later
 * pipeline stage is delayed by exactly as many registers as the stage it
 * meets, so no operand arrives "early" or "late" relative to its partner.
 */
class XSChannelMAC(bw: Int = 32) extends Module {
  val io = IO(new Bundle {
    val f = Input(UInt(bw.W))
    val xsLower = Input(UInt(bw.W))
    val xsHigher = Input(UInt(bw.W))
    val density = Input(UInt(bw.W))
    val accIn = Input(UInt(bw.W))
    val accOut = Output(UInt(bw.W))
  })

  val spec = RealSpec.Float32Spec
  val negSignBit = 0x80000000L.U(bw.W)

  // ---- stage 0: sub1 = xs_higher - xs_lower -------------------------------
  val sub1m = Module(new AddFPGeneric(spec, spec, spec, RoundSpec.roundToEven, PipelineStageConfig.none))
  sub1m.io.x := io.xsHigher
  sub1m.io.y := io.xsLower ^ negSignBit

  val sub1Reg = RegNext(sub1m.io.z)
  val fReg1 = RegNext(io.f)
  val xsHigherReg1 = RegNext(io.xsHigher)
  val densityReg1 = RegNext(io.density)
  val accInReg1 = RegNext(io.accIn)

  // ---- stage 1: mul1 = f * sub1 --------------------------------------------
  val mul1m = Module(new MultFPGeneric(spec, spec, spec, RoundSpec.roundToEven, PipelineStageConfig.none))
  mul1m.io.x := fReg1
  mul1m.io.y := sub1Reg

  val mul1Reg = RegNext(mul1m.io.z)
  val xsHigherReg2 = RegNext(xsHigherReg1)
  val densityReg2 = RegNext(densityReg1)
  val accInReg2 = RegNext(accInReg1)

  // ---- stage 2: sub2 = xs_higher - mul1  (== xs_interp) --------------------
  val sub2m = Module(new AddFPGeneric(spec, spec, spec, RoundSpec.roundToEven, PipelineStageConfig.none))
  sub2m.io.x := xsHigherReg2
  sub2m.io.y := mul1Reg ^ negSignBit

  val xsInterpReg = RegNext(sub2m.io.z)
  val densityReg3 = RegNext(densityReg2)
  val accInReg3 = RegNext(accInReg2)

  // ---- stage 3: mul2 = density * xs_interp ---------------------------------
  val mul2m = Module(new MultFPGeneric(spec, spec, spec, RoundSpec.roundToEven, PipelineStageConfig.none))
  mul2m.io.x := densityReg3
  mul2m.io.y := xsInterpReg

  val mul2Reg = RegNext(mul2m.io.z)
  val accInReg4 = RegNext(accInReg3)

  // ---- stage 4: accOut = accIn + mul2 --------------------------------------
  val addm = Module(new AddFPGeneric(spec, spec, spec, RoundSpec.roundToEven, PipelineStageConfig.none))
  addm.io.x := accInReg4
  addm.io.y := mul2Reg

  val accOutReg = RegNext(addm.io.z)

  io.accOut := accOutReg
}

object XSChannelMAC extends App {
  GenVerilog.generate(new XSChannelMAC())
}
