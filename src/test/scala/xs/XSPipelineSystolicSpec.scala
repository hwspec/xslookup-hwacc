// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSPipelineSystolicSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSPipelineSystolic"

  val n_gridpoints = 225
  val n_xs = 5
  val n_nuclides = 6

  // distinct grid/xsData/density per nuclide, so a wrong nuclide index
  // anywhere in the design shows up as a wrong answer, not a coincidence.
  def gridFor(n: Int): Array[Float] =
    Array.tabulate(n_gridpoints) { i => 1000f + n * 50000f + i * 10f }

  def xsDataFor(n: Int): Array[Array[Float]] =
    Array.tabulate(n_gridpoints, n_xs) { (g, ch) => 1.0f + n * 10f + g * 0.01f + ch * 0.1f }

  def densityFor(n: Int): Float = 1.0f + n * 0.5f

  // same reciprocal-estimate ULP tolerance finding as XSPipelineSpec -- see
  // that spec's comment for the full explanation.
  def ulpClose(a: Float, b: Float, maxUlps: Int = 4): Boolean = {
    val ab = java.lang.Float.floatToIntBits(a)
    val bb = java.lang.Float.floatToIntBits(b)
    Math.abs(ab - bb) <= maxUlps
  }

  def refMacroXs(e: Float): Array[Float] = {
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

  "back-to-back particles, one per cycle, across all nuclides" should
    "match the reference with true 1-lookup/cycle throughput" in {
    simulate(new XSPipelineSystolic(n_nuclides = n_nuclides, n_gridpoints = n_gridpoints,
      n_xs = n_xs)) { dut =>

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
      dut.io.in.valid.poke(true)

      val grid0 = gridFor(0)
      val fixedEnergies = Array(
        grid0.head - 1f, grid0.last + 1f,
        grid0.head, grid0.last,
        grid0(10), grid0(10) + 3f, grid0(100) - 2f, grid0(n_gridpoints / 2) + 1f,
      )
      val streamedEnergies = Array.tabulate(32) { i =>
        grid0(5 + (i * 7) % (n_gridpoints - 10)) + (i % 4).toFloat
      }
      val testEnergies = fixedEnergies ++ streamedEnergies

      val results = scala.collection.mutable.ArrayBuffer[Array[Float]]()

      def collectIfValid(): Unit = {
        if (dut.io.out.valid.peek().litValue == 1) {
          results += Array.tabulate(n_xs) { ch => BigInt2Float(dut.io.out.bits(ch).peek().litValue) }
        }
      }

      // feed one new energy every single cycle -- no stalls -- across the
      // whole n_nuclides-deep chain, the actual 1-input/cycle throughput
      // test for the full multi-nuclide pipeline.
      for (e <- testEnergies) {
        dut.io.in.bits.poke(Float2BigInt(e))
        collectIfValid()
        dut.clock.step()
      }
      // drain the remaining pipeline latency with no new valid input
      dut.io.in.valid.poke(false)
      val drainCycles = n_nuclides * 10 + 10
      for (_ <- 0 until drainCycles) {
        collectIfValid()
        dut.clock.step()
      }

      assert(results.length == testEnergies.length,
        s"expected ${testEnergies.length} results (1 per input, none dropped/duplicated), got ${results.length}")

      for ((e, res) <- testEnergies.zip(results)) {
        val ref = refMacroXs(e)
        for (ch <- 0 until n_xs) {
          assert(ulpClose(res(ch), ref(ch)),
            s"e=$e channel=$ch dut=${res(ch)} ref=${ref(ch)}")
        }
      }
    }
  }
}
