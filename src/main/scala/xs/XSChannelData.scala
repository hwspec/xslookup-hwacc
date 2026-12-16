// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3._
import chisel3.util._
import common.GenVerilog

/*
 * Per-nuclide reaction-channel cross section data store.
 *
 * Corresponds to one nuclide's slice of the reference kernel's
 * `nuclide_xs_data[n_nuclides][n_gridpoints][n_xs]` array: for every energy
 * gridpoint, `n_xs` reaction-channel values (total, elastic scattering,
 * fission, nu-fission, absorption, ...).
 *
 * Storage is one row per gridpoint, holding all `n_xs` channel values
 * together (`SyncReadMem(n_gridpoints, Vec(n_xs, UInt))`), matching how the
 * reference array is laid out in memory (the reaction-channel dimension is
 * the fastest-varying one). This means a single read at a gridpoint index
 * returns every channel's value for that gridpoint in one cycle, instead of
 * needing `n_xs` separate reads.
 *
 * The search engine (BinarySearch/CAMSearch) returns a lower-bound index
 * `pos` plus `pos+1`'s data (`BSRes`/`CAMRes`'s `dataHigh`); this module
 * exposes two independent read ports so both rows (`pos` and `pos+1`) can be
 * fetched at once for interpolation.
 *
 * Multiple nuclides are modeled by instantiating this module once per
 * nuclide (not yet done here) rather than folding the nuclide dimension
 * into one wider memory.
 */
class XSChannelData(n_gridpoints: Int = 225, n_xs: Int = 5,
                     expW: Int = 8, sigW: Int = 23) extends Module {

  val bwdata: Int = 1 + expW + sigW

  val io = IO(new Bundle {
    // write-load port: one reaction-channel word at a time
    val we = Input(Bool())
    val waddrGridpoint = Input(UInt(log2Ceil(n_gridpoints).W))
    val waddrChannel = Input(UInt(log2Ceil(n_xs).W))
    val wdata = Input(UInt(bwdata.W))

    // two read ports: the full row (all n_xs channels) at `pos` and at `pos+1`
    val raddrLow = Input(UInt(log2Ceil(n_gridpoints).W))
    val raddrHigh = Input(UInt(log2Ceil(n_gridpoints).W))
    val rowLow = Output(Vec(n_xs, UInt(bwdata.W)))
    val rowHigh = Output(Vec(n_xs, UInt(bwdata.W)))
  })

  val mem = SyncReadMem(n_gridpoints, Vec(n_xs, UInt(bwdata.W)))

  when(io.we) {
    val wdataVec = VecInit(Seq.fill(n_xs)(io.wdata))
    val wmask = VecInit((0 until n_xs).map(ch => io.waddrChannel === ch.U))
    mem.write(io.waddrGridpoint, wdataVec, wmask)
  }

  io.rowLow := mem.read(io.raddrLow, true.B)
  io.rowHigh := mem.read(io.raddrHigh, true.B)
}

object XSChannelData extends App {
  GenVerilog.generate(new XSChannelData())
}
