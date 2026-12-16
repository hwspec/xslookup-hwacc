// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec

class XSChannelDataSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSChannelData"

  val n_gridpoints = 225
  val n_xs = 5

  // reference table: table(gridpoint)(channel), deterministic but distinct
  // per (gridpoint, channel) pair so any addressing mixup is caught.
  val table: Array[Array[Int]] =
    Array.tabulate(n_gridpoints, n_xs) { (g, ch) => g * n_xs + ch + 1 }

  "basic test" should "pass" in {
    simulate(new XSChannelData(n_gridpoints = n_gridpoints, n_xs = n_xs)) { c =>
      // load every (gridpoint, channel) word
      c.io.we.poke(true)
      for (g <- 0 until n_gridpoints) {
        for (ch <- 0 until n_xs) {
          c.io.waddrGridpoint.poke(g)
          c.io.waddrChannel.poke(ch)
          c.io.wdata.poke(table(g)(ch))
          c.clock.step()
        }
      }
      c.io.we.poke(false)

      // read back full rows at a few gridpoints, checking both the row
      // itself and the "row+1" read together, the way the pipeline will.
      for (g <- Seq(0, 1, 10, 100, n_gridpoints - 2)) {
        c.io.raddrLow.poke(g)
        c.io.raddrHigh.poke(g + 1)
        c.clock.step()

        for (ch <- 0 until n_xs) {
          val low = c.io.rowLow(ch).peek().litValue.toInt
          val high = c.io.rowHigh(ch).peek().litValue.toInt
          assert(low == table(g)(ch),
            s"rowLow mismatch at gridpoint=$g channel=$ch: dut=$low ref=${table(g)(ch)}")
          assert(high == table(g + 1)(ch),
            s"rowHigh mismatch at gridpoint=$g channel=$ch: dut=$high ref=${table(g + 1)(ch)}")
        }
      }
    }
  }
}
