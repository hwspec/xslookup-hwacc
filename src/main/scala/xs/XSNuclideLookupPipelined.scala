// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog

/*
 * Fully-pipelined, 1-input/cycle single-nuclide lookup stage.
 *
 * Unlike XSNuclideLookup (sequential FSM, ~13 cycles/particle), this module
 * accepts a new particle energy every cycle and emits a new macro_xs result
 * every cycle, `totalLatency` cycles later -- true 1 lookup/cycle throughput
 * for one nuclide, computing all n_xs reaction channels in parallel rather
 * than streaming them one at a time through a single shared XSChannelMAC.
 *
 * Requires CAMSearch (not BinarySearch): the whole pipeline here is a pure
 * feedforward datapath with no FSM and no stalls, which only works because
 * CAMSearch is purely combinational (a new key produces a valid result the
 * same cycle, unconditionally). BinarySearch is busy/FSM-based for the
 * duration of a search and cannot accept a new key every cycle, so it
 * cannot be used in this architecture without first being redesigned into
 * a genuinely pipelined (per-stage) search engine (see docs/design-space.md
 * axis A, "pipelined BinarySearch").
 *
 * Latency alignment (T=0 is the cycle the energy input is presented):
 * CAMSearch's pos/data/dataHigh are available combinationally the same
 * cycle (T=0). XSChannelData's rowLow/rowHigh (read at `pos`) are available
 * 1 cycle later (T=1, the SyncReadMem's own registered-read latency) and
 * are delayed 2 more cycles (RegNext chain) to meet Interpolation's `f`,
 * which is available at T=3 (its own fixed 3-cycle latency). `density` is
 * delayed to T=3 the same way. These three (f, xsLower/xsHigher, density)
 * are then fed to n_xs parallel XSChannelMAC instances (one per reaction
 * channel), each accumulating onto `io.accIn` (0 for a standalone single
 * nuclide; the previous nuclide's contribution when chained -- see
 * XSPipelineSystolic), whose own fixed 5-cycle latency produces the final
 * result at T=3+5=8.
 *
 * No backpressure: this is a free-running pipeline (CAMSearch never stalls,
 * SyncReadMem/Interpolation/XSChannelMAC never stall), so `io.in.ready` is
 * hardwired true and `io.out.valid` is a shift register tracking
 * `io.in.valid`, independent of `io.out.ready`. Chaining multiple nuclide
 * stages together turns out *not* to need FIFO buffering between them
 * (an earlier version of this comment assumed it would): since every
 * stage's latency is fixed and nothing stalls, a downstream stage's
 * `io.in.valid` can just be fed directly from the upstream stage's
 * `io.out.valid`, with only the pass-through energy and the accumulator
 * needing their own (plain register, no FIFO) delay matching. See
 * XSPipelineSystolic for how chaining is actually done.
 */
class XSNuclideLookupPipelined(n_gridpoints: Int = 225, n_xs: Int = 5,
                                expW: Int = 8, sigW: Int = 23,
                                debugprint: Boolean = false) extends Module {
  val bw: Int = 1 + expW + sigW
  val bwpos: Int = log2Ceil(n_gridpoints + 1)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(UInt(bw.W)))     // particle energy
    val out = Decoupled(Vec(n_xs, UInt(bw.W)))  // this nuclide's macro_xs contribution

    val density = Input(UInt(bw.W))             // this nuclide's density (held externally)
    val accIn = Input(Vec(n_xs, UInt(bw.W)))    // running total from a previous nuclide, 0 if none

    // energy-grid load
    val we_grid = Input(Bool())
    val addr_grid = Input(UInt(log2Ceil(n_gridpoints).W))
    val data_grid = Input(UInt(bw.W))

    // XS reaction-channel data load
    val we_xsdata = Input(Bool())
    val waddr_xsdata_gridpoint = Input(UInt(log2Ceil(n_gridpoints).W))
    val waddr_xsdata_channel = Input(UInt(log2Ceil(n_xs).W))
    val wdata_xsdata = Input(UInt(bw.W))
  })

  val interpLatency = 3
  val macLatency = 5
  val xsDataReadLatency = 1
  // extra cycles needed so rowLow/rowHigh/density meet Interpolation's `f`
  // at the same cycle (T=3), having already picked up 1 cycle of delay from
  // XSChannelData's own registered read.
  val alignDelay = interpLatency - xsDataReadLatency
  val totalLatency = interpLatency + macLatency // T=0 (energy in) to T=8 (result out)

  io.in.ready := true.B // purely combinational/pipelined, never stalls

  // ---- search engine: CAMSearch only (see module doc above) ----------------
  val cam = Module(new CAMSearch(n_gridpoints, expW, sigW, debugprint))
  cam.io.in.valid := io.in.valid
  cam.io.in.bits := io.in.bits
  cam.io.out.ready := true.B
  cam.io.writeCam := io.we_grid
  cam.io.readCam := false.B
  cam.io.camaddr := io.addr_grid
  cam.io.camWData := io.data_grid

  // ---- XS reaction-channel data ----------------------------------------------
  val xsdata = Module(new XSChannelData(n_gridpoints, n_xs, expW, sigW))
  xsdata.io.we := io.we_xsdata
  xsdata.io.waddrGridpoint := io.waddr_xsdata_gridpoint
  xsdata.io.waddrChannel := io.waddr_xsdata_channel
  xsdata.io.wdata := io.wdata_xsdata
  xsdata.io.raddrLow := cam.io.out.bits.pos
  xsdata.io.raddrHigh := (cam.io.out.bits.pos + 1.U)(bwpos - 1, 0)

  // ---- interpolation factor ---------------------------------------------------
  val interp = Module(new Interpolation(bw))
  interp.io.h := cam.io.out.bits.dataHigh
  interp.io.e := io.in.bits
  interp.io.l := cam.io.out.bits.data

  // ---- delay rowLow/rowHigh/density to land on the same cycle as f (T=3) -----
  def delayN(x: UInt, n: Int): UInt = {
    var cur = x
    for (_ <- 0 until n) { cur = RegNext(cur) }
    cur
  }
  val rowLowAligned = xsdata.io.rowLow.map(x => delayN(x, alignDelay))
  val rowHighAligned = xsdata.io.rowHigh.map(x => delayN(x, alignDelay))
  val densityAligned = delayN(io.density, interpLatency)
  // io.accIn follows the same "presented at T=0, delayed internally to meet
  // f at T=3" convention as io.density, so a caller (XSPipelineSystolic)
  // can feed the previous stage's io.out.bits straight into this stage's
  // io.accIn with no extra delay of its own.
  val accInAligned = (0 until n_xs).map(ch => delayN(io.accIn(ch), interpLatency))

  // ---- n_xs parallel channel MACs (the actual throughput fix) -----------------
  val macs = Seq.tabulate(n_xs) { ch =>
    val mac = Module(new XSChannelMAC(bw))
    mac.io.f := interp.io.y
    mac.io.xsLower := rowLowAligned(ch)
    mac.io.xsHigher := rowHighAligned(ch)
    mac.io.density := densityAligned
    mac.io.accIn := accInAligned(ch)
    mac
  }

  io.out.bits := VecInit(macs.map(_.io.accOut))

  // valid shift register: tracks io.in.valid through the whole fixed-latency
  // pipeline so io.out.valid asserts exactly totalLatency cycles later,
  // regardless of io.out.ready (no backpressure support -- see module doc).
  val validShift = RegInit(VecInit(Seq.fill(totalLatency)(false.B)))
  validShift(0) := io.in.valid
  for (i <- 1 until totalLatency) {
    validShift(i) := validShift(i - 1)
  }
  io.out.valid := validShift(totalLatency - 1)
}

object XSNuclideLookupPipelined extends App {
  GenVerilog.generate(new XSNuclideLookupPipelined())
}
