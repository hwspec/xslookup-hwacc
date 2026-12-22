// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSPipelineSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSPipeline"

  val n_gridpoints = 225
  val n_xs = 5

  // distinct grid/xsData/density per nuclide, so a wrong nuclide index
  // anywhere in the design shows up as a wrong answer, not a coincidence.
  def gridFor(n: Int): Array[Float] =
    Array.tabulate(n_gridpoints) { i => 1000f + n * 50000f + i * 10f }

  def xsDataFor(n: Int): Array[Array[Float]] =
    Array.tabulate(n_gridpoints, n_xs) { (g, ch) => 1.0f + n * 10f + g * 0.01f + ch * 0.1f }

  def densityFor(n: Int): Float = 1.0f + n * 0.5f

  // `Interpolation` is a reciprocal-estimate approximation of division, not
  // exact division -- earlier, shallower-accumulation tests happened to
  // match a Scala-float reference bit-for-bit, but that was a property of
  // those specific values, not a real guarantee. Chaining accIn/accOut
  // across more nuclides surfaces the approximation's inherent ~1 ULP
  // error, so compare with a small ULP tolerance instead of exact equality.
  def ulpClose(a: Float, b: Float, maxUlps: Int = 4): Boolean = {
    val ab = java.lang.Float.floatToIntBits(a)
    val bb = java.lang.Float.floatToIntBits(b)
    Math.abs(ab - bb) <= maxUlps
  }

  def refMacroXs(n_nuclides: Int, e: Float): Array[Float] = {
    val result = Array.fill(n_xs)(0.0f)
    for (n <- 0 until n_nuclides) {
      val grid = gridFor(n)
      val xsData = xsDataFor(n)
      val density = densityFor(n)
      val lower = BinarySearchRef.search[Float](e, grid)
      val eLower = grid(lower)
      val eHigher = grid(lower + 1)
      val f = (eHigher - e) / (eHigher - eLower)
      for (ch <- 0 until n_xs) {
        val xsLower = xsData(lower)(ch)
        val xsHigher = xsData(lower + 1)(ch)
        result(ch) += density * (xsHigher - f * (xsHigher - xsLower))
      }
    }
    result
  }

  for (n_nuclides <- Seq(2, 6); useCAM <- Seq(true, false)) {
    s"$n_nuclides nuclides, several particles (useCAM=$useCAM)" should "match the reference" in {
      simulate(new XSPipeline(n_nuclides = n_nuclides, n_gridpoints = n_gridpoints,
        n_xs = n_xs, useCAM = useCAM)) { dut =>

        for (n <- 0 until n_nuclides) {
          val grid = gridFor(n)
          dut.io.nuclide_grid.poke(n)
          dut.io.we_grid.poke(true)
          for (i <- 0 until n_gridpoints) {
            dut.io.addr_grid.poke(i)
            dut.io.data_grid.poke(Float2BigInt(grid(i)))
            dut.clock.step()
          }
          dut.io.we_grid.poke(false)

          val xsData = xsDataFor(n)
          dut.io.nuclide_xsdata.poke(n)
          dut.io.we_xsdata.poke(true)
          for (g <- 0 until n_gridpoints; ch <- 0 until n_xs) {
            dut.io.waddr_xsdata_gridpoint.poke(g)
            dut.io.waddr_xsdata_channel.poke(ch)
            dut.io.wdata_xsdata.poke(Float2BigInt(xsData(g)(ch)))
            dut.clock.step()
          }
          dut.io.we_xsdata.poke(false)

          dut.io.addr_density.poke(n)
          dut.io.we_density.poke(true)
          dut.io.data_density.poke(Float2BigInt(densityFor(n)))
          dut.clock.step()
          dut.io.we_density.poke(false)
        }

        dut.io.out.ready.poke(true)

        def runOne(e: Float): Unit = {
          while (dut.io.in.ready.peek().litValue == 0) dut.clock.step()
          dut.io.in.valid.poke(true)
          dut.io.in.bits.poke(Float2BigInt(e))
          dut.clock.step()
          dut.io.in.valid.poke(false)

          while (dut.io.out.valid.peek().litValue == 0) dut.clock.step()
          val ref = refMacroXs(n_nuclides, e)
          for (ch <- 0 until n_xs) {
            val got = BigInt2Float(dut.io.out.bits(ch).peek().litValue)
            assert(ulpClose(got, ref(ch)),
              s"n_nuclides=$n_nuclides e=$e channel=$ch dut=$got ref=${ref(ch)}")
          }
          dut.clock.step()
        }

        val grid0 = gridFor(0)
        val testEnergies = Array(
          grid0.head - 1f, grid0.last + 1f,
          grid0.head, grid0.last,
          grid0(10), grid0(10) + 3f, grid0(100) - 2f, grid0(n_gridpoints / 2) + 1f,
        )
        testEnergies.foreach(runOne)
      }
    }
  }
}
