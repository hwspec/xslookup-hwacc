// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSNuclideLookupSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSNuclideLookup"

  val n_gridpoints = 225
  val n_xs = 5
  val density = 2.5f

  // ascending, evenly-spaced -- same style as BinarySearchSpec/CAMSearchSpec
  val grid: Array[Float] = Array.tabulate(n_gridpoints) { i => 1000f + i * 10f }
  // distinct-ish per (gridpoint, channel), small enough to keep FP sums tame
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
    grid.head - 1f, grid.last + 1f,       // out of range both sides
    grid.head, grid.last,                 // exact endpoints
    grid(10), grid(10) + 3f, grid(100) - 2f, grid(n_gridpoints / 2) + 1f,
  )

  for (useCAM <- Seq(true, false)) {
    s"one nuclide, several particles (useCAM=$useCAM)" should "match the reference" in {
      simulate(new XSNuclideLookup(n_gridpoints = n_gridpoints, n_xs = n_xs, useCAM = useCAM)) { dut =>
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
        dut.io.out.ready.poke(true)

        def runOne(e: Float): Unit = {
          while (dut.io.in.ready.peek().litValue == 0) dut.clock.step()
          dut.io.in.valid.poke(true)
          dut.io.in.bits.poke(Float2BigInt(e))
          dut.clock.step()
          dut.io.in.valid.poke(false)

          while (dut.io.out.valid.peek().litValue == 0) dut.clock.step()
          val ref = refMacroXs(e)
          for (ch <- 0 until n_xs) {
            val got = BigInt2Float(dut.io.out.bits(ch).peek().litValue)
            assert(got == ref(ch), s"e=$e channel=$ch dut=$got ref=${ref(ch)}")
          }
          dut.clock.step()
        }

        testEnergies.foreach(runOne)
      }
    }
  }
}
