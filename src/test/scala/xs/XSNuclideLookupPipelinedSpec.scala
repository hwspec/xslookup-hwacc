// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSNuclideLookupPipelinedSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSNuclideLookupPipelined"

  val n_gridpoints = 225
  val n_xs = 5
  val density = 2.5f
  // generous upper bound on the pipeline's fixed latency, just to size the
  // drain loop below -- the test doesn't rely on this being exact.
  val totalLatencyGuess = 10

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

  "back-to-back particles, one per cycle" should "match the reference with true 1-lookup/cycle throughput" in {
    simulate(new XSNuclideLookupPipelined(n_gridpoints = n_gridpoints, n_xs = n_xs)) { dut =>
      dut.io.we_grid.poke(true)
      for (i <- 0 until n_gridpoints) {
        dut.io.addr_grid.poke(i)
        dut.io.data_grid.poke(Float2BigInt(grid(i)))
        dut.clock.step()
      }
      dut.io.we_grid.poke(false)

      dut.io.we_xsdata.poke(true)
      for (g <- 0 until n_gridpoints; ch <- 0 until n_xs) {
        dut.io.waddr_xsdata_gridpoint.poke(g)
        dut.io.waddr_xsdata_channel.poke(ch)
        dut.io.wdata_xsdata.poke(Float2BigInt(xsData(g)(ch)))
        dut.clock.step()
      }
      dut.io.we_xsdata.poke(false)

      dut.io.density.poke(Float2BigInt(density))
      for (ch <- 0 until n_xs) { dut.io.accIn(ch).poke(0) }
      dut.io.out.ready.poke(true)
      dut.io.in.valid.poke(true)

      // fixed boundary/edge cases, then many varied back-to-back interior
      // energies -- all streamed continuously, one new energy per cycle,
      // with no gaps, to actually exercise the throughput claim.
      val fixedEnergies = Array(
        grid.head - 1f, grid.last + 1f,
        grid.head, grid.last,
        grid(10), grid(10) + 3f, grid(100) - 2f, grid(n_gridpoints / 2) + 1f,
      )
      val streamedEnergies = Array.tabulate(32) { i =>
        grid(5 + (i * 7) % (n_gridpoints - 10)) + (i % 4).toFloat
      }
      val testEnergies = fixedEnergies ++ streamedEnergies

      val results = scala.collection.mutable.ArrayBuffer[Array[Float]]()

      def collectIfValid(): Unit = {
        if (dut.io.out.valid.peek().litValue == 1) {
          results += Array.tabulate(n_xs) { ch => BigInt2Float(dut.io.out.bits(ch).peek().litValue) }
        }
      }

      // feed one new energy every single cycle -- no stalls, no re-poking
      // the same value, the actual 1-input/cycle throughput test.
      for (e <- testEnergies) {
        dut.io.in.bits.poke(Float2BigInt(e))
        collectIfValid()
        dut.clock.step()
      }
      // drain the remaining pipeline latency with no new valid input
      dut.io.in.valid.poke(false)
      for (_ <- 0 until (totalLatencyGuess + 5)) {
        collectIfValid()
        dut.clock.step()
      }

      assert(results.length == testEnergies.length,
        s"expected ${testEnergies.length} results (1 per input, none dropped/duplicated), got ${results.length}")

      for ((e, res) <- testEnergies.zip(results)) {
        val ref = refMacroXs(e)
        for (ch <- 0 until n_xs) {
          assert(res(ch) == ref(ch), s"e=$e channel=$ch dut=${res(ch)} ref=${ref(ch)}")
        }
      }
    }
  }
}
