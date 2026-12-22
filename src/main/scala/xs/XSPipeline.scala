// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog

/*
 * Multi-nuclide XS lookup pipeline: n_nuclides resident (search engine,
 * XSChannelData) pairs, extending XSNuclideLookup's single-nuclide FSM with
 * an outer sequential nuclide loop. Each nuclide's contribution is chained
 * into the next via XSChannelMAC's existing accIn/accOut streaming
 * (accIn=0 for the first nuclide, carried forward in resultReg
 * thereafter) -- exactly what that module's accIn/accOut design was built
 * for.
 *
 * One Interpolation and one XSChannelMAC instance are shared/time-
 * multiplexed across all nuclides (not replicated) -- only the search
 * engine and XSChannelData scale with n_nuclides, per the design decision.
 *
 * `density` is now a loadable n_nuclides-sized register file
 * (we_density/addr_density/data_density), unlike XSNuclideLookup's single
 * externally-held wire -- there's more than one nuclide here.
 */
class XSPipeline(n_nuclides: Int = 6, n_gridpoints: Int = 225, n_xs: Int = 5,
                  expW: Int = 8, sigW: Int = 23,
                  useCAM: Boolean = true,
                  debugprint: Boolean = false) extends Module {
  val bw: Int = 1 + expW + sigW
  val bwpos: Int = log2Ceil(n_gridpoints + 1)
  val nuclideW: Int = if (n_nuclides <= 1) 1 else log2Ceil(n_nuclides)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(UInt(bw.W)))     // particle energy
    val out = Decoupled(Vec(n_xs, UInt(bw.W)))  // full macro_xs vector

    // per-nuclide density load
    val we_density = Input(Bool())
    val addr_density = Input(UInt(nuclideW.W))
    val data_density = Input(UInt(bw.W))

    // energy-grid load, routed to the selected nuclide's search engine
    val we_grid = Input(Bool())
    val nuclide_grid = Input(UInt(nuclideW.W))
    val addr_grid = Input(UInt(log2Ceil(n_gridpoints).W))
    val data_grid = Input(UInt(bw.W))

    // XS reaction-channel data load, routed to the selected nuclide's XSChannelData
    val we_xsdata = Input(Bool())
    val nuclide_xsdata = Input(UInt(nuclideW.W))
    val waddr_xsdata_gridpoint = Input(UInt(log2Ceil(n_gridpoints).W))
    val waddr_xsdata_channel = Input(UInt(log2Ceil(n_xs).W))
    val wdata_xsdata = Input(UInt(bw.W))
  })

  val interpLatency = 3
  val macLatency = 5

  // ---- per-nuclide density, a small loadable register file ----------------
  val densityRegs = RegInit(VecInit(Seq.fill(n_nuclides)(0.U(bw.W))))
  when(io.we_density) {
    densityRegs(io.addr_density) := io.data_density
  }

  // ---- n_nuclides resident search engines (CAMSearch or BinarySearch) -----
  case class SearchWires(
    inValid: Bool, inBits: UInt, outReady: Bool,
    inReady: Bool, outValid: Bool,
    pos: UInt, data: UInt, dataHigh: UInt,
  )

  def buildSearchEngine(weThis: Bool, addrThis: UInt, dataThis: UInt): SearchWires = {
    val inValid = Wire(Bool()); inValid := false.B
    val inBits = Wire(UInt(bw.W)); inBits := 0.U
    val outReady = Wire(Bool()); outReady := false.B

    if (useCAM) {
      val cam = Module(new CAMSearch(n_gridpoints, expW, sigW, debugprint))
      cam.io.in.valid := inValid
      cam.io.in.bits := inBits
      cam.io.out.ready := outReady
      cam.io.writeCam := weThis
      cam.io.readCam := false.B
      cam.io.camaddr := addrThis
      cam.io.camWData := dataThis
      SearchWires(inValid, inBits, outReady, cam.io.in.ready, cam.io.out.valid,
        cam.io.out.bits.pos, cam.io.out.bits.data, cam.io.out.bits.dataHigh)
    } else {
      val bs = Module(new BinarySearch(n_gridpoints, expW, sigW, debugprint))
      bs.io.in.valid := inValid
      bs.io.in.bits := inBits
      bs.io.out.ready := outReady
      bs.io.we_table := weThis
      bs.io.addr_table := addrThis
      bs.io.data_table := dataThis
      SearchWires(inValid, inBits, outReady, bs.io.in.ready, bs.io.out.valid,
        bs.io.out.bits.pos, bs.io.out.bits.data, bs.io.out.bits.dataHigh)
    }
  }

  val searchEngines = (0 until n_nuclides).map { i =>
    val weThis = io.we_grid && (io.nuclide_grid === i.U)
    buildSearchEngine(weThis, io.addr_grid, io.data_grid)
  }

  // ---- n_nuclides resident XS reaction-channel data memories ---------------
  val xsDatas = (0 until n_nuclides).map { i =>
    val xsdata = Module(new XSChannelData(n_gridpoints, n_xs, expW, sigW))
    xsdata.io.we := io.we_xsdata && (io.nuclide_xsdata === i.U)
    xsdata.io.waddrGridpoint := io.waddr_xsdata_gridpoint
    xsdata.io.waddrChannel := io.waddr_xsdata_channel
    xsdata.io.wdata := io.wdata_xsdata
    xsdata
  }

  // ---- per-particle, per-nuclide state --------------------------------------
  val energyReg = Reg(UInt(bw.W))
  val nReg = RegInit(0.U(nuclideW.W))
  val posReg = Reg(UInt(bwpos.W))
  val eLowReg = Reg(UInt(bw.W))
  val eHighReg = Reg(UInt(bw.W))
  val resultReg = Reg(Vec(n_xs, UInt(bw.W)))
  val interpCntW = log2Ceil(interpLatency + 1)
  val chCntW = log2Ceil(n_xs + macLatency + 1)
  val chIdxW = log2Ceil(n_xs)
  val interpCntReg = RegInit(0.U(interpCntW.W))
  val chCntReg = RegInit(0.U(chCntW.W))
  val reqSentReg = RegInit(false.B)

  // drive the energy-grid search address into every nuclide's XSChannelData
  // read ports uniformly -- only the currently-active nuclide's posReg is
  // ever meaningful at a given moment, selected out via nReg below.
  for (xsdata <- xsDatas) {
    xsdata.io.raddrLow := posReg
    xsdata.io.raddrHigh := (posReg + 1.U)(bwpos - 1, 0)
  }

  val interp = Module(new Interpolation(bw))
  interp.io.h := eHighReg
  interp.io.e := energyReg
  interp.io.l := eLowReg

  val mac = Module(new XSChannelMAC(bw))
  val chIdx = Mux(chCntReg < n_xs.U, chCntReg(chIdxW - 1, 0), 0.U(chIdxW.W))
  val curRowLow = VecInit(xsDatas.map(_.io.rowLow(chIdx)))(nReg)
  val curRowHigh = VecInit(xsDatas.map(_.io.rowHigh(chIdx)))(nReg)
  mac.io.f := interp.io.y
  mac.io.xsLower := curRowLow
  mac.io.xsHigher := curRowHigh
  mac.io.density := densityRegs(nReg)
  mac.io.accIn := resultReg(chIdx) // 0 for nuclide 0 (reset per-particle), running total after

  // ---- control FSM ---------------------------------------------------------
  object St extends ChiselEnum {
    val sIdle, sSearch, sInterpWait, sChannelLoop, sOutput = Value
  }
  import St._
  val stateReg = RegInit(sIdle)

  io.in.ready := stateReg === sIdle
  io.out.valid := false.B
  io.out.bits := resultReg

  val curSearchInReady = VecInit(searchEngines.map(_.inReady))(nReg)
  val curSearchOutValid = VecInit(searchEngines.map(_.outValid))(nReg)
  val curSearchPos = VecInit(searchEngines.map(_.pos))(nReg)
  val curSearchData = VecInit(searchEngines.map(_.data))(nReg)
  val curSearchDataHigh = VecInit(searchEngines.map(_.dataHigh))(nReg)

  for (i <- 0 until n_nuclides) {
    // one-shot request, demuxed to the currently-active nuclide only
    searchEngines(i).inValid := (stateReg === sSearch) && (nReg === i.U) && !reqSentReg
    searchEngines(i).inBits := energyReg
    searchEngines(i).outReady := (stateReg === sSearch) && (nReg === i.U)
  }

  switch(stateReg) {
    is(sIdle) {
      when(io.in.valid) {
        energyReg := io.in.bits
        nReg := 0.U
        resultReg := VecInit(Seq.fill(n_xs)(0.U(bw.W)))
        stateReg := sSearch
      }
    }
    is(sSearch) {
      when(curSearchInReady && !reqSentReg) {
        reqSentReg := true.B
      }
      when(curSearchOutValid) {
        posReg := curSearchPos
        eLowReg := curSearchData
        eHighReg := curSearchDataHigh
        interpCntReg := 0.U
        reqSentReg := false.B // ready for this nuclide's next use, or the next nuclide's sSearch entry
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
        when(nReg === (n_nuclides - 1).U) {
          stateReg := sOutput
        }.otherwise {
          nReg := nReg + 1.U
          stateReg := sSearch
        }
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

object XSPipeline extends App {
  GenVerilog.generate(new XSPipeline())
}
