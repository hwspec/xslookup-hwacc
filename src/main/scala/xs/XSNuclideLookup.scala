// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog

/*
 * Single-nuclide lookup pipeline: wires together a search engine
 * (CAMSearch by default -- the actual pipeline's choice; BinarySearch for
 * the resource/latency comparison study, via `useCAM`), XSChannelData,
 * Interpolation, and XSChannelMAC to compute one particle's contribution
 * to macro_xs from one nuclide. First point these independently-built and
 * -tested pieces actually talk to each other.
 *
 * Scope: one nuclide, one particle at a time -- no multi-nuclide
 * accumulation chaining yet (that's XSPipeline, built from n_nuclides
 * instances of this). `density` is a single externally-held input, not a
 * loadable register, since there's only one nuclide here.
 *
 * Both search engines are driven uniformly via their Decoupled handshake
 * (`out.valid`), not a hardcoded cycle count: CAMSearch's result appears
 * combinationally the same cycle, BinarySearch's some (not perfectly
 * fixed -- see BinarySearch.scala) number of cycles later. Interpolation
 * and XSChannelMAC, by contrast, are free-running fixed-latency pipelines
 * with no handshake, so once their inputs are held stable, their outputs
 * are referenced directly rather than captured into extra registers.
 */
class XSNuclideLookup(n_gridpoints: Int = 225, n_xs: Int = 5,
                       expW: Int = 8, sigW: Int = 23,
                       useCAM: Boolean = true,
                       debugprint: Boolean = false) extends Module {
  val bw: Int = 1 + expW + sigW
  val bwpos: Int = log2Ceil(n_gridpoints + 1)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(UInt(bw.W)))     // particle energy
    val out = Decoupled(Vec(n_xs, UInt(bw.W)))  // this nuclide's macro_xs contribution

    val density = Input(UInt(bw.W))             // this nuclide's density (held externally)

    // energy-grid load, routed to whichever search engine is instantiated
    val we_grid = Input(Bool())
    val addr_grid = Input(UInt(log2Ceil(n_gridpoints).W))
    val data_grid = Input(UInt(bw.W))

    // XS reaction-channel data load, passed straight through to XSChannelData
    val we_xsdata = Input(Bool())
    val waddr_xsdata_gridpoint = Input(UInt(log2Ceil(n_gridpoints).W))
    val waddr_xsdata_channel = Input(UInt(log2Ceil(n_xs).W))
    val wdata_xsdata = Input(UInt(bw.W))
  })

  val interpLatency = 3
  val macLatency = 5

  // ---- search engine instantiation + load-port dispatch (useCAM) --------
  val searchInValid = Wire(Bool())
  val searchInBits = Wire(UInt(bw.W))
  val searchOutReady = Wire(Bool())
  searchInValid := false.B
  searchInBits := 0.U
  searchOutReady := false.B

  val (searchInReady, searchOutValid, searchPos, searchData, searchDataHigh) =
    if (useCAM) {
      val cam = Module(new CAMSearch(n_gridpoints, expW, sigW, debugprint))
      cam.io.in.valid := searchInValid
      cam.io.in.bits := searchInBits
      cam.io.out.ready := searchOutReady
      cam.io.writeCam := io.we_grid
      cam.io.readCam := false.B
      cam.io.camaddr := io.addr_grid
      cam.io.camWData := io.data_grid
      (cam.io.in.ready, cam.io.out.valid, cam.io.out.bits.pos, cam.io.out.bits.data, cam.io.out.bits.dataHigh)
    } else {
      val bs = Module(new BinarySearch(n_gridpoints, expW, sigW, debugprint))
      bs.io.in.valid := searchInValid
      bs.io.in.bits := searchInBits
      bs.io.out.ready := searchOutReady
      bs.io.we_table := io.we_grid
      bs.io.addr_table := io.addr_grid
      bs.io.data_table := io.data_grid
      (bs.io.in.ready, bs.io.out.valid, bs.io.out.bits.pos, bs.io.out.bits.data, bs.io.out.bits.dataHigh)
    }

  // ---- XS reaction-channel data ------------------------------------------
  val xsdata = Module(new XSChannelData(n_gridpoints, n_xs, expW, sigW))
  xsdata.io.we := io.we_xsdata
  xsdata.io.waddrGridpoint := io.waddr_xsdata_gridpoint
  xsdata.io.waddrChannel := io.waddr_xsdata_channel
  xsdata.io.wdata := io.wdata_xsdata

  // ---- per-particle state -------------------------------------------------
  val energyReg = Reg(UInt(bw.W))
  val posReg = Reg(UInt(bwpos.W))
  val eLowReg = Reg(UInt(bw.W))
  val eHighReg = Reg(UInt(bw.W))
  val resultReg = Reg(Vec(n_xs, UInt(bw.W)))
  val interpCntW = log2Ceil(interpLatency + 1)
  val chCntW = log2Ceil(n_xs + macLatency + 1)
  val chIdxW = log2Ceil(n_xs)
  val interpCntReg = RegInit(0.U(interpCntW.W))
  val chCntReg = RegInit(0.U(chCntW.W))
  // tracks whether the search request has already been accepted (valid &&
  // ready fired once) so `searchInValid` can drop immediately afterward --
  // holding it asserted for the whole wait would make BinarySearch accept a
  // spurious second request the instant it goes idle again (the same cycle
  // its result becomes valid), corrupting its state for the next particle.
  // CAMSearch is unaffected either way since it completes in the same cycle.
  val reqSentReg = RegInit(false.B)

  // xsdata addressing + Interpolation inputs: driven continuously from the
  // captured registers (not state-gated) -- both are "hold inputs stable,
  // reference the output once enough cycles have passed" style blocks, so
  // there's nothing to re-latch once their inputs stop changing.
  xsdata.io.raddrLow := posReg
  xsdata.io.raddrHigh := (posReg + 1.U)(bwpos - 1, 0) // always in-bounds, same as dataHigh

  val interp = Module(new Interpolation(bw))
  interp.io.h := eHighReg
  interp.io.e := energyReg
  interp.io.l := eLowReg

  val mac = Module(new XSChannelMAC(bw))
  val chIdx = Mux(chCntReg < n_xs.U, chCntReg(chIdxW - 1, 0), 0.U(chIdxW.W)) // safe index even past the last issue
  mac.io.f := interp.io.y
  mac.io.xsLower := xsdata.io.rowLow(chIdx)
  mac.io.xsHigher := xsdata.io.rowHigh(chIdx)
  mac.io.density := io.density
  mac.io.accIn := 0.U // only one nuclide contributing here -- no running total yet

  // ---- control FSM ---------------------------------------------------------
  object St extends ChiselEnum {
    val sIdle, sSearch, sInterpWait, sChannelLoop, sOutput = Value
  }
  import St._
  val stateReg = RegInit(sIdle)

  io.in.ready := stateReg === sIdle
  io.out.valid := false.B
  io.out.bits := resultReg

  switch(stateReg) {
    is(sIdle) {
      when(io.in.valid) {
        energyReg := io.in.bits
        stateReg := sSearch
      }
    }
    is(sSearch) {
      // one-shot request: deasserts as soon as it's accepted, so it can
      // never still be asserted on the cycle the engine goes idle again.
      searchInValid := !reqSentReg
      searchInBits := energyReg
      searchOutReady := true.B
      when(searchInValid && searchInReady) {
        reqSentReg := true.B
      }
      when(searchOutValid) {
        posReg := searchPos
        eLowReg := searchData
        eHighReg := searchDataHigh
        interpCntReg := 0.U
        reqSentReg := false.B // ready for the next particle's sSearch entry
        stateReg := sInterpWait
      }
    }
    is(sInterpWait) {
      interpCntReg := interpCntReg + 1.U
      when(interpCntReg === (interpLatency - 1).U) {
        chCntReg := 0.U
        stateReg := sChannelLoop
      }
    }
    is(sChannelLoop) {
      chCntReg := chCntReg + 1.U
      when(chCntReg >= macLatency.U) {
        resultReg((chCntReg - macLatency.U)(chIdxW - 1, 0)) := mac.io.accOut
      }
      when(chCntReg === (n_xs + macLatency - 1).U) {
        stateReg := sOutput
      }
    }
    is(sOutput) {
      io.out.valid := true.B
      when(io.out.ready) {
        stateReg := sIdle
      }
    }
  }
}

object XSNuclideLookup extends App {
  GenVerilog.generate(new XSNuclideLookup())
}
