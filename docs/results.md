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
wrapper `XSKernelSystolicAXI`) is now verified end to end: Scala/ChiselSim
(back-to-back streaming, no gaps, `n_nuclides in {2, 6}`), cocotb/Verilator
simulation, and real FPGA hardware -- all functionally passing. `
XSKernelSystolicAXI` is now the project's gwscript top. **Open issue:** the
real-hardware build does not close timing on the `clkout1_primitive` clock
(see "Real FPGA hardware" below) -- functional correctness is confirmed, but
the reported Fmax for that clock is not yet trustworthy. Investigating the
critical path is the current goal.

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
  adjacent floats) -- verified 2026-12-26. Run on a remote host with the
  actual V80 card attached (this repo's local machine has no FPGA; `aved`/
  `buildhw`/`programhw`/`testhw` show `pending` in the local `.gwstatus` for
  that reason, not because anything failed). **Functional correctness
  confirmed; timing closure is not** -- see below.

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

### Resource usage (`XSKernelSystolicAXI`, 6 nuclides, fully-pipelined systolic)

```
Resource usage
--------------------------------------------------------------
Resource                       Used      Available      Util%
--------------------------------------------------------------
CLB LUTs                     139899        2574208       5.43
CLB Registers                  71209        5148416       1.38
Block RAM Tile                    62           3741       1.66
URAM                               0           1925       0.00
Bonded IOB                       269            702      38.32
--------------------------------------------------------------
```

`139899 / 6 ~ 23.3K LUTs/nuclide` -- a first concrete measurement of the
systolic architecture's area cost, and noticeably higher than the ~9,475
LUTs/nuclide projected in `docs/design-space.md` (Axis F) for the
*sequential* `XSPipeline` design. Expected: `XSPipelineSystolic` replicates
the whole per-nuclide datapath (its own `CAMSearch`, `XSChannelData`,
`Interpolation`, and all `n_xs` `XSChannelMAC` instances) once per stage with
nothing shared, in exchange for 1-input/cycle throughput instead of
`XSPipeline`'s ~13xn_nuclides cycles/particle -- this is the first real
area-vs-throughput number for that trade-off, not yet a problem by itself at
5.43% of the V80's LUT budget.

### Timing (`XSKernelSystolicAXI`, 6 nuclides, fully-pipelined systolic)

```
-----------------------------------------------------------------------------------------------
Path group (clock)                        Period ns   Freq MHz     WNS ns     WHS ns  ~Fmax MHz
-----------------------------------------------------------------------------------------------
clk_pl_0                                     10.000     100.00      5.649      0.035      229.8
clk_pl_2                                      4.000     250.00      0.460      0.031      282.5
clkout1_primitive                            10.000     100.00     -3.138      0.013       76.1
-----------------------------------------------------------------------------------------------
TIMING NOT MET - see timing_summary.rpt
```

**TIMING NOT MET, not a clean result.** `clk_pl_0` and `clk_pl_2` are
comparable to (or, for `clk_pl_2`, better than) the single-nuclide
`XSNuclideLookupAXI` baseline above, but `clkout1_primitive` regressed from
barely-passing (104.1 MHz, +0.391 ns WNS) to clearly failing (76.1 MHz,
-3.138 ns WNS). Leading hypotheses, neither yet confirmed against the actual
`timing_summary.rpt` (FPGA synthesis only runs on a remote host, not locally):
control/reset fan-out across the 6 replicated `XSNuclideLookupPipelined`
stages, or placement/routing congestion from 6 independent copies of
`CAMSearch`'s wide single-cycle 225-entry combinational compare (already the
likely reason `clkout1_primitive` was barely passing even at 1 nuclide).
**Investigating the specific failing path is the current next step** -- not
yet root-caused.

## Open comparisons / pending results

- **`clkout1_primitive` TIMING NOT MET on `XSKernelSystolicAXI`** -- the
  current top-priority open item. Needs the actual `timing_summary.rpt`'s
  failing path (not available locally) to move past hypothesis; see
  "Timing (`XSKernelSystolicAXI`...)" above.
- **`XSKernelAXI` (sequential) on real FPGA hardware** -- not run yet.
  Everything else (RTL, Scala tests, cocotb simulation) is ready for it;
  deprioritized since `XSKernelSystolicAXI` is the current throughput-first
  focus and is already running on real hardware.
- `useCAM=false` (`BinarySearch`) resource usage and timing, for the
  actual CAM-vs-binary-search comparison this repo is built around --
  still deferred. Doesn't apply to `XSKernelSystolicAXI`/
  `XSNuclideLookupPipelined` at all: that architecture requires `CAMSearch`
  specifically (see that module's own doc comment on why `BinarySearch`
  can't support a stall-free 1-input/cycle pipeline as-is).
- A real-hardware cycle-count/throughput report for `XSKernelSystolicAXI`
  (actual achieved cycles/particle or cycles for an N-particle run, read
  back from the DUT rather than inferred) -- requested next, not yet built;
  `debugprint`'s `printf`-based cycle timestamps are simulation-only and
  don't exist on real silicon, so this needs a new AXI-readable counter
  register.
