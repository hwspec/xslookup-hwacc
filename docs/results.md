# xslookup-hwacc: results

Snapshot of what's been verified so far, and the FPGA numbers gathered for
it. For design rationale, module-by-module notes, and the roadmap, see
[docs/implementation.md](implementation.md); this file only tracks results.

## Current milestone

The single-nuclide XS lookup pipeline (`XSNuclideLookup` / its AXI-Lite
wrapper `XSNuclideLookupAXI`) is verified end to end, at every level:
Scala/ChiselSim unit tests, cocotb/Verilator simulation, and real FPGA
hardware -- all passing, all bit-exact against the reference computation.

The multi-nuclide *sequential* pipeline (`XSPipeline` / its AXI-Lite wrapper
`XSKernelAXI`) is verified at the Scala/ChiselSim level
(`n_nuclides in {2, 6}` x `useCAM in {true, false}`) and through cocotb/
Verilator simulation (6 nuclides, default `useCAM=true`). **Not yet run on
real FPGA hardware.**

The multi-nuclide *fully-pipelined, 1-input/cycle* systolic pipeline
(`XSNuclideLookupPipelined` chained into `XSPipelineSystolic` / its AXI-Lite
wrapper `XSKernelSystolicAXI`) is verified end to end -- Scala/ChiselSim,
cocotb/Verilator, and real FPGA hardware -- and is now the project's
gwscript top. `elapsedCycles_r` (a hardware-only elapsed-cycle measurement)
and `resultQ` (a buffer enabling safe burst feeding) have since been added
and verified in Scala/ChiselSim and cocotb/Verilator, confirming true
back-to-back 1-cycle/particle throughput through the AXI-Lite wrapper, not
just inside the core pipeline (see "Burst feeding" below).

**`clkout1_primitive` timing closure: fixed (2026-12-31/2027-01-01).** Real
Vivado `timing_summary.rpt` data (copied from the remote build host) showed
every worst violated path was a variant of the same chokepoint: `CAMSearch`'s
225-entry comparator/priority-encoder tree feeding `Interpolation`'s first
pipeline register *combinationally, same cycle, no register in between* --
37-41 logic levels, 13.474ns against the 10ns budget. Fix: register
`CAMSearch`'s output (and the energy pass-through, to stay aligned) before
it's consumed, in `XSNuclideLookupPipelined` -- splits "search" and
"subtract-and-capture" into two cycles, at the cost of +1 cycle/nuclide
stage (`totalLatency` 8 -> 9; throughput unchanged, still 1/cycle). Verified
in Scala/ChiselSim, cocotb/Verilator, and confirmed on real FPGA hardware:
`clkout1_primitive` now closes with margin (`+0.740 ns`, `~108.0 MHz`,
*above* the 100 MHz target) -- see "Timing" below.

**Current priority: sustain continuous particle feeding without relying on
ever-larger buffers.** `q_len` only buffers a *finite* burst (256, the
current confirmed-working value, caps a burst at ~51 particles); simply
growing it is not a reliable path forward -- bumping it to 4096 broke the
real-hardware build for no measurable benefit (see "`q_len=4096`
experiment" below), and even a working larger buffer would only raise the
burst-size ceiling, not provide genuinely indefinite throughput. Need
either a way to drive the existing design continuously within `q_len=256`
(e.g. interleaving host pushes/pops instead of batch push-then-drain-all,
so total particles processed is no longer bounded by buffer depth) or a
different approach altogether.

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
| `XSKernelSystolicAXISpec` | `XSKernelSystolicAXI`, `n_nuclides in {2, 6}`, over AXI-Lite (single-outstanding-particle) |
| `XSAXISpec` | `XSAXI` (superseded gwscript top; still passes standalone) |

### Precision finding: reciprocal-estimate interpolation and accumulation depth

`Interpolation`'s reciprocal estimate approximates division rather than
computing it exactly. Every test up through `XSChannelMACSpec`'s 4-nuclide
chained-accumulation case happened to match a Scala-float (exact-division)
reference bit-for-bit -- a property of those specific operand values, not a
guarantee. `XSPipelineSpec`'s `n_nuclides=6` case was the first to chain
enough real `accIn`/`accOut` accumulations with varied operand magnitudes to
surface the approximation's inherent error: consistently 1-2 ULP, identical
between `useCAM=true`/`false` (confirming it's not a search-engine or wiring
bug -- `n_nuclides=2` matched exactly). `XSPipelineSpec` now compares with a
4-ULP tolerance instead of exact equality. Worth watching as nuclide counts
grow toward the paper's realistic 250 -- more accumulations, more chances for
this to show up, though the magnitude itself isn't expected to grow.

## cocotb/Verilator simulation (`make -f Makefile.gw xs`)

- **`XSNuclideLookupAXI`** (single nuclide, default `useCAM=true` config):
  passing, 8 particle energies x 5 reaction channels, bit-exact against a
  `numpy.float32`-precision Python reference (verified 2026-12-19).
- **`XSKernelAXI`** (6 nuclides, sequential, default `useCAM=true` config):
  passing, same 8 energies x 5 channels, within the 4-ULP tolerance (see
  "Precision finding" above) against the same style of Python reference
  extended to loop over all 6 nuclides (verified 2026-12-23). Superseded as
  the gwscript top by `XSKernelSystolicAXI` below; still builds/passes
  standalone.
- **`XSKernelSystolicAXI`** (6 nuclides, fully-pipelined systolic, now the
  gwscript top): passing, same 8 energies x 5 channels, within the 4-ULP
  tolerance, same reference style (verified 2026-12-25). Same
  `tb_xs.py`/`xs.py` bridge as `XSKernelAXI` -- the register map is
  byte-for-byte identical, so no testbench changes were needed to retarget.

### `elapsedCycles_r`: measuring real throughput without AXI-Lite overhead contaminating it

First attempt (`cycleCount_r`, a plain free-running 32-bit counter read
before/after a push-poll-pop sequence) was wrong: on real FPGA hardware it
reported **19,898.6 cycles/particle**, ~240x the cocotb/Verilator number
(83.4 cycles/particle) for the same test, because every `readWord`/
`writeWord` is a real AXI-Lite/PCIe round trip on hardware but free in
simulation -- the counter was measuring host/driver latency, not the DUT.
Replaced with `elapsedCycles_r`, driven entirely by the DUT's own
`dut.io.in`/`dut.io.out` valid/ready signals (re-arms on every `startFeed_w`
write, freezes the instant every particle fed since that arm has both been
accepted and completed), so host polling afterward is invisible to it.
cocotb/Verilator with the one-particle-at-a-time usage pattern reports a
dead-consistent **`[55, 55, 55, 55, 55, 55, 55, 55]` cycles/particle**
(current, post-timing-fix value; was `49` before `totalLatency` went from 8
to 9 -- see "Current priority" above) -- exactly `n_nuclides x
XSNuclideLookupPipelined.totalLatency + 1 = 6x9+1`, i.e. the DUT's real
pipeline latency, not an AXI round trip. **Confirmed on real FPGA hardware
too** (2027-01-01): identical `[55, 55, ..., 55]`, matching cocotb/
ChiselSim exactly.

### Burst feeding: `resultQ` and true back-to-back throughput through the AXI wrapper

`XSPipelineSystolic` itself always supported 1-input/cycle throughput (see
`XSPipelineSystolicSpec`), but `XSKernelSystolicAXI`'s original output path
(a single-slot result-capture register) could silently drop a result that
completed while a previous one was still draining -- safe only for the
one-particle-at-a-time usage pattern. Added `resultQ`, a FIFO of pending
`Vec(n_xs)` result vectors between `dut.io.out` and the word-at-a-time
`outQ` drain, so every completion is captured regardless of drain state.
Verified by pushing many particles back-to-back (all `pushInQ_w` writes
first, one `startFeed_w`, no polling in between) and checking
`elapsedCycles_r` lands near "latency + N", not "N x latency": for a
30-particle burst, `elapsedCycles_r=84` (`= 54 + 30`, i.e. `n_nuclides x
totalLatency + N`), vs. an `N x 55 ~ 1,650` one-at-a-time equivalent. Zero
results dropped, all bit-exact (ULP-tolerant) against the reference.
Confirmed in Scala/ChiselSim, cocotb/Verilator, *and* real FPGA hardware
(2027-01-01) -- all three report the identical `84`. With the current "push
all, poll until every word is ready, then drain all" host
pattern, `outQ` is the binding constraint on max burst size: `q_len / n_xs`
particles (~51 at the current `q_len=256`), not `q_len` itself -- see
`XSKernelSystolicAXI`'s own doc comment for the full reasoning. Genuinely
*indefinite* (not burst-sized) 1-cycle throughput through this specific
32-bit AXI-Lite output port is a separate, harder problem -- see "Current
priority" above.

## Real FPGA hardware (`gwscript testhw`, AMD Alveo V80 w/ AVED)

- **`XSAXI`** (`CAMSearch` alone, the original/superseded gwscript top):
  passing, verified 2026-12-15.
- **`XSNuclideLookupAXI`** (default `useCAM=true` config): passing, bit-exact
  against the Python reference on every (energy, channel) pair tested,
  verified 2026-12-20. `testhw` itself took 0.3s of a 1.6s total `gwscript`
  run (an already-built/programmed board).
- **`XSKernelSystolicAXI`** (6 nuclides, fully-pipelined systolic, now the
  gwscript top): `testhw` passing, every (energy, channel) pair within the
  same 1-2 ULP tolerance seen at the Scala/cocotb level (e.g.
  `e=1103.0 ch=3`: got `-1680.8270263671875` vs ref `-1680.826904296875`,
  adjacent floats) -- first verified 2026-12-26, with timing closure still
  failing at that point (see "Timing" below). Run on a remote host with the
  actual V80 card attached (this repo's local machine has no FPGA; `aved`/
  `buildhw`/`programhw`/`testhw` show `pending` in the local `.gwstatus` for
  that reason, not because anything failed). **Re-verified 2027-01-01 after
  the `clkout1_primitive` timing fix**: `testhw` still passing, and
  `elapsedCycles_r`/burst-test values now confirmed on real hardware for the
  first time -- `55` cycles/particle and `84` cycles for a 30-particle
  burst, identical to the Scala/ChiselSim and cocotb/Verilator numbers.
  **Functional correctness and timing closure both confirmed.**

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

Tiny footprint against the V80's fabric, as expected for a single-nuclide
instance. The `useCAM=false` (`BinarySearch`) comparison run -- the actual
point of keeping `BinarySearch` around -- is **still pending**.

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
`clkout1_primitive`, but only barely on `clk_pl_2` (+0.129 ns WNS against a
250 MHz target, ~258.3 MHz estimated Fmax). Worth re-checking once the
`useCAM=false` run exists and once `XSPipeline` replicates the search engine
`n_nuclides` times (only the search engine + `XSChannelData` scale with
`n_nuclides` in the planned design -- `Interpolation`/`XSChannelMAC` are
shared/time-multiplexed, so they don't).

### Resource usage (`XSKernelSystolicAXI`, 6 nuclides, fully-pipelined systolic, q_len=256)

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

`139362 / 6 ~ 23.2K LUTs/nuclide` -- noticeably higher than the ~9,475
LUTs/nuclide projected in `docs/design-space.md` (Axis F) for the
*sequential* `XSPipeline` design, as expected: `XSPipelineSystolic`
replicates the whole per-nuclide datapath (its own `CAMSearch`,
`XSChannelData`, `Interpolation`, and all `n_xs` `XSChannelMAC` instances)
once per stage with nothing shared, in exchange for 1-input/cycle throughput
instead of `XSPipeline`'s ~13xn_nuclides cycles/particle. Not a problem by
itself at 5.41% of the V80's LUT budget. (Measured just after the
`clkout1_primitive` timing fix below -- LUTs actually went *down* slightly
from the pre-fix `140257`, and registers up slightly to `71554`, the
expected cost of the fix's one new register stage per nuclide.)

### Timing (`XSKernelSystolicAXI`, 6 nuclides, fully-pipelined systolic, q_len=256): FIXED

```
Path group (clock)                        Period ns   Freq MHz     WNS ns     WHS ns  ~Fmax MHz
-----------------------------------------------------------------------------------------------
clk_pl_0                                     10.000     100.00      5.777      0.035      236.8
clk_pl_2                                      4.000     250.00      0.116      0.027      257.5
clkout1_primitive                            10.000     100.00      0.740      0.011      108.0
-----------------------------------------------------------------------------------------------
All timing constraints met.
```

**`clkout1_primitive` now closes, with margin** (`+0.740 ns`, `~108.0 MHz`,
above the 100 MHz target) -- fixed 2027-01-01, confirmed on real FPGA
hardware. Previously failed identically across three independent builds
(`-3.138`, `-3.965`, `-3.141 ns`, all ~76 MHz) regardless of `q_len` or the
`resultQ`/`elapsedCycles_r` additions. Root cause, confirmed directly from a
copied `timing_summary.rpt` rather than guessed: every worst violated path
was `CAMSearch`'s 225-entry comparator/priority-encoder tree feeding
`Interpolation`'s first pipeline register *combinationally, same cycle, no
register in between* (37-41 logic levels, 13.474ns against the 10ns
budget). Fix: register `CAMSearch`'s output (and the energy pass-through)
before it's consumed, in `XSNuclideLookupPipelined` -- `totalLatency` went
from 8 to 9 cycles/nuclide-stage as a result (throughput unchanged, still
1/cycle; see "`elapsedCycles_r`"/"Burst feeding" above for the updated
numbers, also confirmed on real hardware).

### `q_len=4096` experiment: reverted

Briefly bumped `q_len` 256 -> 4096 to test larger bursts (see "Burst
feeding" above). Resource/timing looked unremarkable, but the real-hardware
build failed overall (`CRITICAL WARNING: Failed to write hardware handoff
data into Hardware Platform` during `.xsa` generation). Reverting `q_len`
back to 256 builds and runs successfully, confirming a real causal link --
but the actual mechanism isn't understood, since resource/timing at
q_len=4096 didn't look dramatically different. Not pursuing deeper buffers
further for now; see "Current priority" above for the alternative being
considered instead.

## Open comparisons / pending results

- **Continuous (not just burst-sized) particle feeding** -- see "Current
  priority" above. Likely direction: interleaved host-side draining
  (popping results as they appear instead of waiting for a full batch) to
  decouple throughput from buffer depth; not yet designed or implemented.
- **`XSKernelAXI` (sequential) on real FPGA hardware** -- not run yet;
  deprioritized since `XSKernelSystolicAXI` is the current focus.
- `useCAM=false` (`BinarySearch`) resource usage and timing -- still
  deferred, and doesn't apply to `XSKernelSystolicAXI`/
  `XSNuclideLookupPipelined` at all (that architecture requires `CAMSearch`
  specifically).
