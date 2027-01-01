// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2025, UChicago Argonne, LLC.
// Main author: Kazutomo Yoshii <kazutomo@anl.gov>. See LICENSE in project root.

package xs

import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.flatspec.AnyFlatSpec
import garageworks._
import garageworks.AxiModuleParamsHelper._
import xs.FPBigIntUtil.{Float2BigInt, BigInt2Float}

class XSKernelSystolicAXISpec extends AnyFlatSpec with ChiselSim {

  val n_gridpoints = 225
  val n_xs = 5

  def gridFor(n: Int): Array[Float] =
    Array.tabulate(n_gridpoints) { i => 1000f + n * 50000f + i * 10f }

  def xsDataFor(n: Int): Array[Array[Float]] =
    Array.tabulate(n_gridpoints, n_xs) { (g, ch) => 1.0f + n * 10f + g * 0.01f + ch * 0.1f }

  def densityFor(n: Int): Float = 1.0f + n * 0.5f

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

  // see XSPipelineSpec/XSPipelineSystolicSpec for why: Interpolation's
  // reciprocal estimate is an approximation, not exact division -- chained
  // accIn/accOut accumulation across several nuclides surfaces ~1-2 ULP of
  // difference against an exact-division Scala reference.
  def ulpClose(a: Float, b: Float, maxUlps: Int = 4): Boolean = {
    val ab = java.lang.Float.floatToIntBits(a)
    val bb = java.lang.Float.floatToIntBits(b)
    Math.abs(ab - bb) <= maxUlps
  }

  for (n_nuclides <- Seq(2, 6)) {
    s"XSKernelSystolicAXI, $n_nuclides nuclides" should "match the reference over AXI-Lite" in {
      val const1val = 0xbeefcafeL
      val const2val = getGitHash
      val p = XSKernelSystolicAXIParams.default(const1val, const2val)
        .copy(n_nuclides = n_nuclides, n_gridpoints = n_gridpoints, n_xs = n_xs)

      simulate(new XSKernelSystolicAXI(p, debugprint = true)) { dut =>
        val bfm = new Axi4Lite32BFM[XSKernelSystolicAXI](dut)
        bfm.initMaster()

        bfm.expectVal(p.const1_r, const1val)
        bfm.expectVal(p.const2_r, const2val)

        for (n <- 0 until n_nuclides) {
          val grid = gridFor(n)
          for (i <- 0 until n_gridpoints) {
            bfm.writeVal(p.fillGrid_w + (n * n_gridpoints + i) * 4, Float2BigInt(grid(i)))
          }
          val xsData = xsDataFor(n)
          for (g <- 0 until n_gridpoints; ch <- 0 until n_xs) {
            val offset = n * n_gridpoints * n_xs + g * n_xs + ch
            bfm.writeVal(p.fillXsData_w + offset * 4, Float2BigInt(xsData(g)(ch)))
          }
          bfm.writeVal(p.fillDensity_w + n * 4, Float2BigInt(densityFor(n)))
        }

        // single-outstanding-particle usage pattern -- see XSKernelSystolicAXI's
        // own doc comment on why that's required (no backpressure in the dut).
        def runOne(e: Float): Unit = {
          bfm.expectVal(p.inQCnt_r, 0)
          bfm.writeVal(p.pushInQ_w, Float2BigInt(e))
          bfm.expectVal(p.inQCnt_r, 1)
          bfm.writeVal(p.startFeed_w, 1)

          while (bfm.readVal(p.outQCnt_r) < n_xs) {}

          val ref = refMacroXs(n_nuclides, e)
          for (ch <- 0 until n_xs) {
            val got = BigInt2Float(bfm.readVal(p.popOutQ_r))
            assert(ulpClose(got, ref(ch)),
              s"n_nuclides=$n_nuclides e=$e channel=$ch dut=$got ref=${ref(ch)}")
          }
        }

        val grid0 = gridFor(0)
        val testEnergies = Array(
          grid0.head - 1f, grid0.last + 1f,
          grid0.head, grid0.last,
          grid0(10), grid0(10) + 3f, grid0(100) - 2f, grid0(n_gridpoints / 2) + 1f,
        )

        testEnergies.foreach(runOne)

        // sanity-check elapsedCycles_r (hardware-only measurement, immune to
        // AXI-Lite polling overhead -- see XSKernelSystolicAXI's own doc
        // comment): after the last runOne() call, it should report
        // something close to one particle's real pipeline latency
        // (n_nuclides * XSNuclideLookupPipelined.totalLatency cycles),
        // definitely not the thousands of cycles a naive free-running
        // before/after AXI read would show.
        val stageLatency = 9 // XSNuclideLookupPipelined.totalLatency: searchRegLatency(1) + interpLatency(3) + macLatency(5)
        val expectedLatency = n_nuclides * stageLatency
        val elapsed = bfm.readVal(p.elapsedCycles_r)
        assert(elapsed >= expectedLatency && elapsed < expectedLatency * 3,
          s"elapsedCycles_r=$elapsed outside the expected ballpark of ~$expectedLatency cycles " +
            s"(n_nuclides=$n_nuclides)")

        // Burst test: push many particles back-to-back -- all pushInQ_w
        // writes first, a single startFeed_w, no polling in between -- to
        // actually exercise more than one particle in flight through this
        // wrapper at once. Only safe now because of resultQ (see
        // XSKernelSystolicAXI's own doc comment); before that fix, a
        // completion arriving mid-drain of a previous one would have been
        // silently dropped. elapsedCycles_r should land near
        // "pipeline latency + N" for a true back-to-back burst, not
        // "N x pipeline latency" (the one-at-a-time case above).
        val nBurst = 30 // well under q_len/n_xs ~ 51 at the current default q_len=256
        val burstEnergies = Array.tabulate(nBurst) { i =>
          grid0(5 + (i * 7) % (n_gridpoints - 10)) + (i % 4).toFloat
        }

        bfm.expectVal(p.inQCnt_r, 0)
        for (e <- burstEnergies) {
          bfm.writeVal(p.pushInQ_w, Float2BigInt(e))
        }
        bfm.expectVal(p.inQCnt_r, nBurst)
        bfm.writeVal(p.startFeed_w, 1)

        while (bfm.readVal(p.outQCnt_r) < nBurst * n_xs) {}

        for (e <- burstEnergies) {
          val ref = refMacroXs(n_nuclides, e)
          for (ch <- 0 until n_xs) {
            val got = BigInt2Float(bfm.readVal(p.popOutQ_r))
            assert(ulpClose(got, ref(ch)),
              s"burst n_nuclides=$n_nuclides e=$e channel=$ch dut=$got ref=${ref(ch)}")
          }
        }

        val burstElapsed = bfm.readVal(p.elapsedCycles_r)
        val oneAtATimeEquivalent = nBurst * expectedLatency
        assert(burstElapsed < oneAtATimeEquivalent / 2,
          s"burst elapsedCycles_r=$burstElapsed should be far below the one-at-a-time " +
            s"equivalent of ~$oneAtATimeEquivalent cycles (N=$nBurst x latency=$expectedLatency) " +
            s"-- that gap is the actual proof results were produced back-to-back, not serialized")
        assert(burstElapsed <= expectedLatency + nBurst + 40,
          s"burst elapsedCycles_r=$burstElapsed higher than the expected ballpark of " +
            s"~${expectedLatency + nBurst} (latency + $nBurst back-to-back particles)")
      }
    }
  }
}
