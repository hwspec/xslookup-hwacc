// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import garageworks._
import garageworks.AxiModuleParamsHelper._
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSNuclideLookupAXISpec extends AnyFlatSpec with ChiselSim {

  val n_gridpoints = 225
  val n_xs = 5
  val density = 2.5f

  val grid: Array[Float] = Array.tabulate(n_gridpoints) { i => 1000f + i * 10f }
  val xsData: Array[Array[Float]] =
    Array.tabulate(n_gridpoints, n_xs) { (g, ch) => 1.0f + g * 0.01f + ch * 0.1f }

  def refMacroXs(e: Float): Array[Float] = {
    val lower = BinarySearchRef.search[Float](e, grid)
    val eLower = grid(lower)
    val eHigher = grid(lower + 1)
    val f = (eHigher - e) / (eHigher - eLower)
    Array.tabulate(n_xs) { ch =>
      val xsLower = xsData(lower)(ch)
      val xsHigher = xsData(lower + 1)(ch)
      density * (xsHigher - f * (xsHigher - xsLower))
    }
  }

  val testEnergies = Array(
    grid.head - 1f, grid.last + 1f,
    grid.head, grid.last,
    grid(10), grid(10) + 3f, grid(100) - 2f, grid(n_gridpoints / 2) + 1f,
  )

  for (useCAM <- Seq(true, false)) {
    s"XSNuclideLookupAXI (useCAM=$useCAM)" should "match the reference over AXI-Lite" in {
      val const1val = 0xbeefcafeL
      val const2val = getGitHash
      val p = XSNuclideLookupAXIParams.default(const1val, const2val)
        .copy(n_gridpoints = n_gridpoints, n_xs = n_xs, useCAM = useCAM)

      simulate(new XSNuclideLookupAXI(p, debugprint = true)) { dut =>
        val bfm = new Axi4Lite32BFM[XSNuclideLookupAXI](dut)
        bfm.initMaster()

        bfm.expectVal(p.const1_r, const1val)
        bfm.expectVal(p.const2_r, const2val)

        for (i <- 0 until n_gridpoints) {
          bfm.writeVal(p.fillGrid_w + i * 4, Float2BigInt(grid(i)))
        }
        for (g <- 0 until n_gridpoints; ch <- 0 until n_xs) {
          bfm.writeVal(p.fillXsData_w + (g * n_xs + ch) * 4, Float2BigInt(xsData(g)(ch)))
        }
        bfm.writeVal(p.density_rw, Float2BigInt(density))
        bfm.expectVal(p.density_rw, Float2BigInt(density))

        def runOne(e: Float): Unit = {
          bfm.expectVal(p.inQCnt_r, 0)
          bfm.writeVal(p.pushInQ_w, Float2BigInt(e))
          bfm.expectVal(p.inQCnt_r, 1)
          bfm.writeVal(p.startFeed_w, 1)
          // inQCnt_r==0 only means the energy was accepted into the
          // pipeline, not that the multi-cycle search+interpolate+MAC path
          // has produced a result yet -- wait for outQ to actually hold all
          // n_xs words of this particle's result.
          while (bfm.readVal(p.outQCnt_r) < n_xs) {}

          val ref = refMacroXs(e)
          for (ch <- 0 until n_xs) {
            val got = BigInt2Float(bfm.readVal(p.popOutQ_r))
            assert(got == ref(ch), s"e=$e channel=$ch dut=$got ref=${ref(ch)}")
          }
        }

        testEnergies.foreach(runOne)
      }
    }
  }
}
