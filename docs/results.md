# xslookup-hwacc: results

Snapshot of what's been verified so far, and the FPGA numbers gathered for
it. For architecture and design rationale, see
[docs/implementation.md](implementation.md); for the design-choice space,
see [docs/design-space.md](design-space.md). This file only tracks results.

## Current status

| Pipeline | Scala/ChiselSim | cocotb/Verilator | Real FPGA hardware |
|---|---|---|---|
| Single-nuclide (`XSNuclideLookupAXI`) | passing | passing | passing, bit-exact |
| Sequential multi-nuclide (`XSKernelAXI`, superseded) | passing | passing | not run |
| Systolic multi-nuclide (`XSKernelSystolicAXI`, gwscript top) | passing | passing | passing, timing closed |

`XSKernelSystolicAXI`'s `clkout1_primitive` timing closure and its
`elapsedCycles_r`/burst-feeding throughput are both now confirmed on real
hardware (2027-01-01) -- see "Real FPGA hardware" below for the numbers and
[docs/implementation.md](implementation.md) for the root cause and fix.

**Current priority: sustain continuous particle feeding without relying on
ever-larger buffers.** `q_len` only buffers a *finite* burst (256, the
current confirmed-working value, caps a burst at ~51 particles); simply
growing it is not a reliable path forward -- bumping it to 4096 broke the
real-hardware build for no measurable benefit (see "`q_len=4096` experiment"
below), and even a working larger buffer would only raise the burst-size
ceiling, not provide genuinely indefinite throughput. Need either a way to
drive the existing design continuously within `q_len=256` (e.g. interleaving
host pushes/pops instead of batch push-then-drain-all) or a different
approach altogether.

## Scala/ChiselSim tests (`sbt test` / `mill test`)

All passing as of this writing (16 suites):

| Spec | Covers |
|---|---|
| `BinarySearchSpec` | `BinarySearch`/`BinarySearchFP`, incl. `dataHigh` |
| `CAMSearchSpec` | `CAMSearch`/`CAMSearchFP`, incl. `dataHigh`/`found` |
| `FPComparatorSpec` / `FPComparatorSimSpec` | FP32 comparators |
| `InterpolationSpec` | `Interpolation` (reciprocal estimate), `InterpolationWithHardFloat` |
| `SRAMtestSpec` | `SRAMtest` memory microbenchmark |
| `XSChannelDataSpec` | `XSChannelData` memory/addressing, standalone |
| `XSChannelMACSpec` | `XSChannelMAC` throughput + chained accumulation, hand-fed inputs |
| `XSNuclideLookupSpec` | `XSNuclideLookup`, both `useCAM=true`/`false`, raw ports |
| `XSNuclideLookupAXISpec` | `XSNuclideLookupAXI`, both `useCAM=true`/`false`, over AXI-Lite |
| `XSNuclideLookupPipelinedSpec` | `XSNuclideLookupPipelined`, back-to-back 1-input/cycle streaming, raw ports |
| `XSPipelineSpec` | `XSPipeline`, `n_nuclides in {2, 6}` x `useCAM in {true, false}` |
| `XSKernelAXISpec` | `XSKernelAXI`, same 4 combinations, over AXI-Lite |
| `XSPipelineSystolicSpec` | `XSPipelineSystolic`, `n_nuclides = 6`, back-to-back 1-input/cycle streaming, raw ports |
| `XSKernelSystolicAXISpec` | `XSKernelSystolicAXI`, `n_nuclides in {2, 6}`, over AXI-Lite (single-outstanding-particle + burst) |
| `XSAXISpec` | `XSAXI` (superseded gwscript top; still passes standalone) |

**Precision finding**: `Interpolation`'s reciprocal estimate approximates
division, not exact -- chaining enough `accIn`/`accOut` accumulations
(`XSPipelineSpec`'s `n_nuclides=6` case) surfaces a ~1-2 ULP error against an
exact-division Scala reference, identical between `useCAM=true`/`false`
(confirming it's not a wiring bug; `n_nuclides=2` matches exactly). Not a
correctness bug -- see `docs/implementation.md`'s `Interpolation.scala`
notes. Multi-nuclide tests compare with a 4-ULP tolerance instead of exact
equality as a result.

## cocotb/Verilator simulation (`make -f Makefile.gw xs`)

- **`XSNuclideLookupAXI`**: passing, 8 energies x 5 channels, bit-exact
  against a `numpy.float32`-precision Python reference (2026-12-19).
- **`XSKernelAXI`** (superseded): passing, same 8x5, 4-ULP tolerance
  (2026-12-23).
- **`XSKernelSystolicAXI`** (gwscript top): passing, same 8x5, 4-ULP
  tolerance (2026-12-25). Same `tb_xs.py`/`xs.py` bridge as `XSKernelAXI` --
  the register map is byte-for-byte identical, so no testbench changes were
  needed to retarget.

**`elapsedCycles_r`** (hardware-only elapsed-cycle measurement -- see
`docs/implementation.md` for why a naive free-running-counter design was
tried first and found wrong): one-particle-at-a-time usage reports a
dead-consistent **`[55, 55, 55, 55, 55, 55, 55, 55]` cycles/particle**
(post-timing-fix value; was `49` before `totalLatency` went from 8 to 9) --
exactly `n_nuclides x totalLatency + 1 = 6x9+1`. **Confirmed identical on
real FPGA hardware** (2027-01-01).

**Burst feeding** (`resultQ` -- see `docs/implementation.md`): pushing 30
particles back-to-back (all `pushInQ_w` writes first, one `startFeed_w`, no
polling in between) gives `elapsedCycles_r=84` (`= 54 + 30`, i.e.
`n_nuclides x totalLatency + N`), vs. an `N x 55 ~ 1,650` one-at-a-time
equivalent. Zero results dropped, all bit-exact (ULP-tolerant). **Confirmed
identical (`84`) in Scala/ChiselSim, cocotb/Verilator, and real FPGA
hardware** (2027-01-01). `outQ` is the binding constraint on max burst size
under the current host pattern: `q_len / n_xs` particles (~51 at
`q_len=256`), not `q_len` itself.

## Real FPGA hardware (`gwscript testhw`, AMD Alveo V80 w/ AVED)

- **`XSAXI`** (superseded): passing, verified 2026-12-15.
- **`XSNuclideLookupAXI`**: passing, bit-exact against the Python reference
  on every (energy, channel) pair, verified 2026-12-20. `testhw` itself took
  0.3s of a 1.6s total `gwscript` run (an already-built/programmed board).
- **`XSKernelSystolicAXI`** (gwscript top): passing, every (energy, channel)
  pair within the same 1-2 ULP tolerance seen at the Scala/cocotb level
  (e.g. `e=1103.0 ch=3`: got `-1680.8270263671875` vs ref
  `-1680.826904296875`, adjacent floats). First verified 2026-12-26 with
  timing closure still failing at that point; **re-verified 2027-01-01
  after the timing fix**, with `elapsedCycles_r`/burst values (`55`/`84`)
  now also confirmed on real hardware for the first time. Run on a remote
  host with the actual V80 card attached (this repo's local machine has no
  FPGA; `aved`/`buildhw`/`programhw`/`testhw` show `pending` in the local
  `.gwstatus` for that reason, not because anything failed).

### Resource usage (`XSNuclideLookupAXI`, `useCAM=true`)

```
Resource usage
--------------------------------------------------------------
Resource                       Used      Available      Util%
--------------------------------------------------------------
CLB LUTs                      29296        2574208       1.14
CLB Registers                 24145        5148416       0.47
Block RAM Tile                   12           3741       0.32
URAM                              0           1925       0.00
--------------------------------------------------------------
```

Tiny footprint, as expected for a single-nuclide instance. `useCAM=false`
(`BinarySearch`) comparison run -- **still pending**.

### Timing (`XSNuclideLookupAXI`, `useCAM=true`)

```
Timing
-----------------------------------------------------------------------------------------------
Path group (clock)                        Period ns   Freq MHz     WNS ns     WHS ns  ~Fmax MHz
-----------------------------------------------------------------------------------------------
clk_pl_0                                     10.000     100.00      5.763      0.028      236.0
clk_pl_2                                      4.000     250.00      0.129      0.028      258.3
clkout1_primitive                            10.000     100.00      0.391      0.036      104.1
-----------------------------------------------------------------------------------------------
```

Closes on all three clock domains -- comfortably on `clk_pl_0`/
`clkout1_primitive`, barely on `clk_pl_2` (+0.129 ns WNS, ~258.3 MHz
estimated Fmax).

### Resource usage (`XSKernelSystolicAXI`, 6 nuclides, q_len=256)

```
Resource usage
--------------------------------------------------------------
Resource                       Used      Available      Util%
--------------------------------------------------------------
CLB LUTs                     139362        2574208       5.41
CLB Registers                  71554        5148416       1.39
Block RAM Tile                 64.5           3741       1.72
URAM                               0           1925       0.00
Bonded IOB                       269            702      38.32
--------------------------------------------------------------
```

`139362 / 6 ~ 23.2K LUTs/nuclide` -- well above the ~9,475 LUTs/nuclide
projected for the sequential `XSPipeline` (`docs/design-space.md` Axis F),
as expected since nothing is shared across nuclides here. 5.41% of the V80's
LUT budget. Measured just after the `clkout1_primitive` timing fix --
essentially unchanged from the pre-fix build (`140257` LUTs / `71106`
registers), confirming the fix's one new register stage per nuclide cost
almost nothing.

### Timing (`XSKernelSystolicAXI`, 6 nuclides, q_len=256): FIXED

```
Path group (clock)                        Period ns   Freq MHz     WNS ns     WHS ns  ~Fmax MHz
-----------------------------------------------------------------------------------------------
clk_pl_0                                     10.000     100.00      5.777      0.035      236.8
clk_pl_2                                      4.000     250.00      0.116      0.027      257.5
clkout1_primitive                            10.000     100.00      0.740      0.011      108.0
-----------------------------------------------------------------------------------------------
All timing constraints met.
```

`clkout1_primitive` now closes with margin (`+0.740 ns`, `~108.0 MHz`, above
the 100 MHz target) -- fixed and confirmed on real FPGA hardware 2027-01-01.
Previously failed identically across three independent builds (`-3.138`,
`-3.965`, `-3.141 ns`, all ~76 MHz) regardless of `q_len` or the `resultQ`/
`elapsedCycles_r` additions. Root cause (confirmed from a real copied
`timing_summary.rpt`, not guessed) and fix: see `docs/implementation.md`'s
`XSNuclideLookupPipelined.scala` notes.

### `q_len=4096` experiment: reverted

Briefly bumped `q_len` 256 -> 4096 to test larger bursts. Resource/timing
looked unremarkable, but the real-hardware build failed overall (`CRITICAL
WARNING: Failed to write hardware handoff data into Hardware Platform`
during `.xsa` generation). Reverting back to 256 builds and runs
successfully, confirming a real causal link -- but the actual mechanism
isn't understood, since resource/timing at `q_len=4096` didn't look
dramatically different. Not pursuing deeper buffers further; see "Current
priority" above for the alternative being considered instead.

## Open items

- **Continuous (not just burst-sized) particle feeding** -- see "Current
  priority" above. Likely direction: interleaved host-side draining
  (popping results as they appear instead of waiting for a full batch);
  not yet designed.
- **`XSKernelAXI` (sequential) on real FPGA hardware** -- not run yet;
  deprioritized since `XSKernelSystolicAXI` is the current focus.
- `useCAM=false` (`BinarySearch`) resource usage and timing -- still
  deferred, and doesn't apply to the systolic pipeline at all (it requires
  `CAMSearch` specifically).
