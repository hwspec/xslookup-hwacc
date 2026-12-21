# xslookup-hwacc: results

Snapshot of what's been verified so far, and the FPGA numbers gathered for
it. For design rationale, module-by-module notes, and the roadmap, see
[docs/implementation.md](implementation.md); this file only tracks results.

## Current milestone

The single-nuclide XS lookup pipeline (`XSNuclideLookup` / its AXI-Lite
wrapper `XSNuclideLookupAXI`) is verified end to end, at every level:
Scala/ChiselSim unit tests, cocotb/Verilator simulation, and real FPGA
hardware — all passing, all bit-exact against the reference computation.

The multi-nuclide pipeline (`XSPipeline`, extending this to `n_nuclides`) is
not built yet.

## Scala/ChiselSim tests (`sbt test` / `mill test`)

All passing as of this writing (12 suites):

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
| `XSAXISpec` | `XSAXI` (superseded gwscript top; still passes standalone) |

## cocotb/Verilator simulation (`make -f Makefile.gw xs`)

`gwtests/tb_xs.py` against `XSNuclideLookupAXI` (default `useCAM=true`
config): **passing**, 8 particle energies × 5 reaction channels, bit-exact
against a `numpy.float32`-precision Python reference (verified 2026-12-19).

## Real FPGA hardware (`gwscript testhw`, AMD Alveo V80 w/ AVED)

- **`XSAXI`** (`CAMSearch` alone, the original/superseded gwscript top):
  passing, verified 2026-12-15.
- **`XSNuclideLookupAXI`** (default `useCAM=true` config): passing, bit-exact
  against the Python reference on every (energy, channel) pair tested,
  verified 2026-12-20. `testhw` itself took 0.3s of a 1.6s total `gwscript`
  run (an already-built/programmed board).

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
instance. The `useCAM=false` (`BinarySearch`) comparison run — the actual
point of keeping `BinarySearch` around — is **still pending**.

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

Closes on all three clock domains — comfortably on `clk_pl_0`/
`clkout1_primitive`, but only barely on `clk_pl_2` (+0.129 ns WNS against a
250 MHz target, ~258.3 MHz estimated Fmax). Worth re-checking once the
`useCAM=false` run exists and once `XSPipeline` replicates the search engine
`n_nuclides` times (only the search engine + `XSChannelData` scale with
`n_nuclides` in the planned design — `Interpolation`/`XSChannelMAC` are
shared/time-multiplexed, so they don't).

## Open comparisons / pending results

- `useCAM=false` (`BinarySearch`) resource usage and timing, for the
  actual CAM-vs-binary-search comparison this repo is built around.
- `XSPipeline` (multi-nuclide) — not built yet; no results to report.
- FPGA bring-up for the multi-nuclide pipeline, once it exists.
