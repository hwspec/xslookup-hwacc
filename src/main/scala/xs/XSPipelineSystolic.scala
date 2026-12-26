// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog

/*
 * Fully-pipelined, 1-input/cycle multi-nuclide XS lookup pipeline: a
 * systolic chain of n_nuclides XSNuclideLookupPipelined stages, one per
 * nuclide, each computing all n_xs reaction channels in parallel for its
 * own nuclide and accumulating onto a running macro_xs total that flows
 * stage to stage -- the throughput-first counterpart to XSPipeline (which
 * is the sequential/area-efficient FSM looping one shared datapath over
 * n_nuclides nuclides, ~13*n_nuclides cycles/particle). This module accepts
 * a new particle energy every single cycle and, after a fixed pipeline
 * fill latency, emits a finished n_xs-wide macro_xs vector every cycle.
 *
 * Per XSNuclideLookupPipelined's own doc comment: no FIFO buffering is
 * needed between stages. Every stage has the same fixed latency
 * (totalLatency) and nothing in the chain ever stalls (CAMSearch is purely
 * combinational; the rest is feed-forward), so:
 *
 *  - io.in.valid simply ripples stage to stage: stage(i+1).io.in.valid is
 *    wired directly from stage(i).io.out.valid.
 *  - the particle's energy, which XSNuclideLookupPipelined does not itself
 *    forward, is carried alongside in an explicit external delay chain, one
 *    totalLatency-cycle delay per hop, so stage(i+1) receives the exact
 *    same energy value stage(i) received, exactly totalLatency cycles later
 *    -- precisely when stage(i+1)'s own "T=0" arrives.
 *  - the running accumulator needs no extra delay at all: stage(i)'s
 *    io.out.bits becomes available exactly on the cycle that is stage(i+1)'s
 *    own T=0, and XSNuclideLookupPipelined's io.accIn is defined (see its
 *    own alignment comment) to be presented at that stage's T=0 and is
 *    delayed internally (by interpLatency) to meet `f` -- so
 *    stage(i+1).io.accIn can be wired directly from stage(i).io.out.bits
 *    with no extra registers in between.
 *
 * Total latency, energy in to final macro_xs vector out, is
 * n_nuclides * XSNuclideLookupPipelined.totalLatency cycles. Throughput is
 * still exactly 1 lookup/cycle (for the whole material, all n_nuclides),
 * since every stage accepts a new input every cycle independently.
 *
 * Only the search engine (CAMSearch) and XSChannelData are replicated, one
 * instance per nuclide, each inside its own XSNuclideLookupPipelined stage
 * -- same "what scales with n_nuclides" split as XSPipeline, just realized
 * as independent per-nuclide pipeline stages rather than a single
 * time-shared datapath looped by an FSM.
 *
 * Requires CAMSearch (not BinarySearch) for the same reason
 * XSNuclideLookupPipelined does -- see that module's doc comment.
 */
class XSPipelineSystolic(n_nuclides: Int = 6, n_gridpoints: Int = 225, n_xs: Int = 5,
                          expW: Int = 8, sigW: Int = 23,
                          debugprint: Boolean = false) extends Module {
  val bw: Int = 1 + expW + sigW
  val nuclideW: Int = if (n_nuclides <= 1) 1 else log2Ceil(n_nuclides)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(UInt(bw.W)))     // particle energy
    val out = Decoupled(Vec(n_xs, UInt(bw.W)))  // full macro_xs vector

    // per-nuclide density load (resident register file, like XSPipeline)
    val we_density = Input(Bool())
    val addr_density = Input(UInt(nuclideW.W))
    val data_density = Input(UInt(bw.W))

    // energy-grid load, routed to the selected nuclide's stage
    val we_grid = Input(Bool())
    val nuclide_grid = Input(UInt(nuclideW.W))
    val addr_grid = Input(UInt(log2Ceil(n_gridpoints).W))
    val data_grid = Input(UInt(bw.W))

    // XS reaction-channel data load, routed to the selected nuclide's stage
    val we_xsdata = Input(Bool())
    val nuclide_xsdata = Input(UInt(nuclideW.W))
    val waddr_xsdata_gridpoint = Input(UInt(log2Ceil(n_gridpoints).W))
    val waddr_xsdata_channel = Input(UInt(log2Ceil(n_xs).W))
    val wdata_xsdata = Input(UInt(bw.W))
  })

  io.in.ready := true.B // purely combinational/pipelined, never stalls

  // ---- per-nuclide density, a small loadable register file ------------------
  val densityRegs = RegInit(VecInit(Seq.fill(n_nuclides)(0.U(bw.W))))
  when(io.we_density) {
    densityRegs(io.addr_density) := io.data_density
  }

  def delayN(x: UInt, n: Int): UInt = {
    var cur = x
    for (_ <- 0 until n) { cur = RegNext(cur) }
    cur
  }

  // ---- n_nuclides chained XSNuclideLookupPipelined stages --------------------
  val stages = Seq.tabulate(n_nuclides) { i =>
    val stage = Module(new XSNuclideLookupPipelined(n_gridpoints, n_xs, expW, sigW, debugprint))
    stage.io.density := densityRegs(i)
    stage.io.we_grid := io.we_grid && (io.nuclide_grid === i.U)
    stage.io.addr_grid := io.addr_grid
    stage.io.data_grid := io.data_grid
    stage.io.we_xsdata := io.we_xsdata && (io.nuclide_xsdata === i.U)
    stage.io.waddr_xsdata_gridpoint := io.waddr_xsdata_gridpoint
    stage.io.waddr_xsdata_channel := io.waddr_xsdata_channel
    stage.io.wdata_xsdata := io.wdata_xsdata
    stage
  }

  val totalLatency = stages.head.totalLatency

  // energy delay chain: stage(i) must see the same energy stage(i-1) saw,
  // exactly totalLatency cycles later (its own T=0).
  val energyChain = scala.collection.mutable.ArrayBuffer[UInt]()
  energyChain += io.in.bits
  for (i <- 1 until n_nuclides) {
    energyChain += delayN(energyChain(i - 1), totalLatency)
  }

  for (i <- 0 until n_nuclides) {
    stages(i).io.in.bits := energyChain(i)
    if (i == 0) {
      stages(i).io.in.valid := io.in.valid
      stages(i).io.accIn := VecInit(Seq.fill(n_xs)(0.U(bw.W)))
    } else {
      stages(i).io.in.valid := stages(i - 1).io.out.valid
      stages(i).io.accIn := stages(i - 1).io.out.bits
    }
    stages(i).io.out.ready := true.B
  }

  io.out.bits := stages.last.io.out.bits
  io.out.valid := stages.last.io.out.valid
}

object XSPipelineSystolic extends App {
  GenVerilog.generate(new XSPipelineSystolic())
}
