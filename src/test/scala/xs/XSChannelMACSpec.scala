// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

import scala.util.Random

class XSChannelMACSpec extends AnyFlatSpec with ChiselSim {
  behavior of "XSChannelMAC"

  val rng = new Random(42)
  val latency = 5

  case class MACInput(f: Float, xsLower: Float, xsHigher: Float, density: Float, accIn: Float)

  def refXsInterp(p: MACInput): Float = p.xsHigher - p.f * (p.xsHigher - p.xsLower)
  def refAccOut(p: MACInput): Float = p.accIn + p.density * refXsInterp(p)

  def runtest(inputs: Array[MACInput]): Unit = {
    simulate(new XSChannelMAC) { dut =>
      for (i <- 0 until inputs.length + latency) {
        if (i < inputs.length) {
          val in = inputs(i)
          dut.io.f.poke(Float2BigInt(in.f))
          dut.io.xsLower.poke(Float2BigInt(in.xsLower))
          dut.io.xsHigher.poke(Float2BigInt(in.xsHigher))
          dut.io.density.poke(Float2BigInt(in.density))
          dut.io.accIn.poke(Float2BigInt(in.accIn))
        }
        if (i >= latency) {
          val res = BigInt2Float(dut.io.accOut.peek().litValue)
          val in = inputs(i - latency)
          val ref = refAccOut(in)
          assert(res == ref, s"$i: dut=$res did not match ref=$ref for $in")
        }
        dut.clock.step()
      }
    }
  }

  "interpolate + accumulate" should "pass, streamed back-to-back (throughput test)" in {
    val fixed = Array(
      MACInput(f = 0.0f, xsLower = 1.0f, xsHigher = 3.0f, density = 2.0f, accIn = 0.0f),
      MACInput(f = 1.0f, xsLower = 1.0f, xsHigher = 3.0f, density = 2.0f, accIn = 0.0f),
      MACInput(f = 0.5f, xsLower = 1.0f, xsHigher = 3.0f, density = 2.0f, accIn = 10.0f),
    )
    val rnd = Array.tabulate(5) { _ =>
      MACInput(
        f = rng.nextFloat(),
        xsLower = rng.nextFloat(),
        xsHigher = rng.nextFloat() + 1.0f, // keep well clear of xsLower
        density = rng.nextFloat(),
        accIn = rng.nextFloat() * 10.0f,
      )
    }
    runtest(fixed ++ rnd)
  }

  "chained accumulation across multiple nuclides" should "match sequential Scala accumulation" in {
    // Mirrors how XSPipeline will use this: one channel's running total fed
    // back in as accIn for the next nuclide's contribution, accIn=0 to start.
    val nNuclides = 4
    val perNuclide = Array.tabulate(nNuclides) { _ =>
      (rng.nextFloat(), rng.nextFloat(), rng.nextFloat() + 1.0f, rng.nextFloat())
    }

    var acc = 0.0f
    val chained = perNuclide.map { case (f, xsLower, xsHigher, density) =>
      val in = MACInput(f, xsLower, xsHigher, density, acc)
      acc = refAccOut(in)
      in
    }
    runtest(chained)
  }
}
