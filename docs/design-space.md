# xslookup-hwacc: design space

A map of the design choices available for PPA optimization, assembled before
starting an optimization loop on top of the `XSKernelAXI` baseline. For
design rationale and what's actually been built, see
[docs/implementation.md](implementation.md); for numbers gathered so far, see
[docs/results.md](results.md). This file only tracks the *choices*, not
results.

## Current baseline

`XSKernelAXI` (6 nuclides, `useCAM=true`, FP32 throughout, linear
interpolation via the table-based reciprocal estimate, fully sequential --
one particle/one nuclide in flight at a time). See `docs/results.md` for its
verification status and the single-nuclide (`XSNuclideLookupAXI`) FPGA
numbers gathered so far.

## Goal: target figure of merit

Normalized throughput, mirroring the paper's own comparison methodology
(Table 4's "Monte Carlo XS Lookup FOM [Lookups/s]" alongside die area/power;
Table 6's "Normalized Performance [lookups/sec/transistor]" and
"Architecture Efficiency [% of baseline]"). FPGA-specific adaptation:

- **Lookups/sec per LUT** -- our analogue to the paper's lookups/sec per
  transistor (LUTs being the FPGA's countable logic resource).
- **Lookups/sec per watt**, **lookups/sec per $** -- relevant, to compute once
  a Vivado power report exists (not gathered yet -- only resource usage and
  timing so far) and the V80 card's cost is known.
- **Lookups/sec per mm^2** -- deprioritized/optional. No clean notion of "die
  area used by our design" for FPGA the way there is for an ASIC tapeout;
  would need prorating the V80's die area by resource-utilization fraction,
  which is a much shakier approximation than the other three.

**The comparison has to be full-chip throughput, not one instance's** -- the
paper's 8.36B lookups/sec WSE-2 figure comes from tiling the kernel across
the *whole* chip (Section 4.5), not one PE. Full-chip throughput here =
(per-instance lookups/sec) x (how many independent instances fit in the
resource budget), mirroring that same tiling idea.

**Back-of-envelope target, updated with real measured numbers (was: ~30
instances assumed, not measured):**

1. **1 lookup/cycle per instance** -- **confirmed, built** (see (E) below):
   `XSPipelineSystolic`/`XSKernelSystolicAXI`.
2. **How many instances fit in the V80's resource budget** -- now
   measurable: a full `XSKernelSystolicAXI` instance (6 nuclides) costs
   `139,362` LUTs measured (see (E)/`docs/results.md`). `2,574,208 / 139,362
   ~ 18` instances -- **fewer than the ~30 originally assumed**, not more.
   `18 x 300x10^6 x 1 = 5.4x10^9` lookups/sec at the aspirational 300 MHz --
   **below**, not above, the paper's measured WSE-2 full-machine figure
   (8.36x10^9 lookups/sec). FP16/FP24 (Axis C) and search-engine choice
   (Axis A) remain the concrete levers for closing this gap, now against a
   harder, real target instead of a hopeful one.
3. **~300 MHz achievable** -- **the `clkout1_primitive` timing problem (see
   (E) below) is fixed (2027-01-01)**: that clock now closes at `~108 MHz`
   (`+0.740 ns` WNS, all timing constraints met), up from the ~76 MHz
   failure. Still well short of the 300 MHz aspiration, but for a different,
   simpler reason now: the current design just hasn't been tried at a
   higher clock -- `clk_pl_0`/`clk_pl_2` already reach 236-257 MHz actual
   Fmax, suggesting more headroom exists. Whether 300 MHz specifically is
   reachable also depends on whether the AVED platform shell allows
   retargeting the kernel clock to a custom frequency, or only offers a
   fixed set of reference clocks -- worth confirming on the platform side,
   and re-running timing analysis at a higher target frequency, before
   assuming either way.

**Important caveat on comparability**: this 5.4x10^9 figure is a *pure
compute* throughput ceiling (and an aspirational one at that, given point 3
above) -- it doesn't account for any communication overhead (host
<-> FPGA particle feed/PCIe bandwidth, output collection, or any inter-instance
coordination a future design might add). The paper's 8.36x10^9 WSE-2 number,
by contrast, is a *measured, real* full-machine result that already bakes in
its communication overhead -- the paper itself found that overhead added
~21% on top of its own idealized single-PE-extrapolated cycle count (Section
5). So our two numbers aren't directly comparable yet: ours is closer to
that paper's "idealized optimal cycle count" baseline than to its real
measured figure. Getting a genuinely comparable number needs our own
overhead sources identified and accounted for, not just the compute core's
throughput.

**FP16 and stochastic interpolation (axes C and D) are both techniques from
this same paper**, and are relevant levers toward dependencies (2) and (3)
above, not just independent precision/accuracy experiments: both reduce
per-stage hardware (smaller multipliers/adders for FP16; collapsing 3 of
`XSChannelMAC`'s 5 stages into a compare+mux for stochastic interpolation),
which should help both area (more instances fit -> (2)) and critical path
(higher achievable fMax -> (3)). Worth prioritizing alongside the two-level
`CAMSearch` hybrid, not after it.

## A. Search engine

| Variant | Status | Expected PPA direction |
|---|---|---|
| `CAMSearch` (current baseline) | Built, measured (FPGA numbers in `docs/results.md`, both 1- and 6-nuclide builds) | O(`n_gridpoints`) comparators per nuclide, 1-cycle lookup, register-array table (`camReg` is `RegInit(VecInit(...))`, not `SyncReadMem` -- costs LUTs/FF at any size, never infers Block RAM) -- area scales badly with grid size, latency doesn't |
| `BinarySearch` | Built (Scala + cocotb), **not yet measured on FPGA** | O(1) comparator reused, ~log2(`n_gridpoints`) cycles, table is a `SyncReadMem` -- at realistic sizes (e.g. `n_gridpoints=10,000`) this should infer actual Block RAM rather than LUTs/registers, making it cost mostly the (currently under-used) BRAM budget instead of the (already-strained) LUT budget. Likely necessary, not just worth comparing, once gridpoint count approaches realistic scale -- see (F) |
| Two-level hybrid: coarse index + small `CAMSearch` per energy band | **Not built -- next item to build** | FPGA-native equivalent of the WSE-2's energy-band decomposition (see note below), *without* porting its neighbor-communication/sorting machinery -- a monolithic FPGA can just address the right band's small memory bank directly instead of physically routing particles between isolated cores. Keeps `CAMSearch` in the design (small, per-band instances) while avoiding one giant flat CAM's area cost. Caveat: XSBench's energy grids are randomly sampled then sorted -- non-uniformly spaced -- so the coarse step likely can't be free arithmetic (a fixed-width bucket computed from a subtract+shift); it probably needs some search over band-boundary values too (small, e.g. a tiny `BinarySearch` over a few hundred-ish boundaries), making this a genuine CAM/BinarySearch hybrid rather than "pure CAM." Also note: total comparator count summed across all of one nuclide's per-band CAMs is roughly the same as one flat CAM of the same total size -- the savings come from only *activating* one band's small CAM per lookup, not from less total hardware existing |
| **Pipelined `BinarySearch`** (unrolled into stages, one comparator/table-slice per stage, like a pipelined SRT divider) | **Not built -- the innovative part of this investigation** | Resolves the real tension between (A) and (E): plain `BinarySearch` is area-efficient at realistic gridpoint scale but can't accept a new key while mid-search (busy/FSM-based), so it can't support the 1-lookup/cycle systolic goal; plain `CAMSearch` supports 1/cycle but is area-infeasible at scale (see (F)). A pipelined `BinarySearch` aims to get both: O(log N)-stage pipeline, each stage holding a different particle's partial search state, 1-input/cycle throughput, area between plain `BinarySearch` (cheapest, not pipelined) and flat `CAMSearch` (1/cycle, but O(N)) |

**On porting the WSE-2's energy decomposition directly**: considered and deliberately not pursued as a literal port. The WSE-2 needs decomposition + neighbor-to-neighbor sorting/round-robin communication (Sections 3-5 of the paper) specifically because it has *no off-chip memory at all* and each of its ~850,000 PEs can only hold 48 kB and talk to its 4 neighbors. The V80 has neither constraint (centralized, directly-addressable BRAM; HBM/DDR off-chip too) -- porting the WSE-2's full communication/sorting/load-balancing scheme would import real complexity to solve a per-core-memory problem this architecture doesn't have. The *idea* (decompose a big table into bands) still transfers -- see the two-level hybrid above -- just via direct addressing, not particle migration.

## B. Interpolation / division

| Variant | Status | Expected PPA direction |
|---|---|---|
| Reciprocal estimate, table only (current) | Built, baseline | 3-cycle, cheap, but the ~1-2 ULP error after chained `accIn`/`accOut` accumulation (found in `XSPipelineSpec`) |
| Reciprocal estimate + 1 Newton-Raphson refinement stage | Not built | ~2-3 more pipeline stages, modest extra area (reuses existing `AddFPGeneric`/`MultFPGeneric`), should close most/all of the ULP gap, stays fully pipelined -- cheapest way to fix the precision finding |
| Exact division, pipelined (SRT/digit-recurrence unrolled into stages) | Not built | Exact result, 1/cycle throughput, but needs *replicated* per-stage subtractor/digit-select logic -- real area and ~dozen-cycle latency increase vs. current |
| Exact division, non-pipelined (`InterpolationWithHardFloat`/`DivSqrtRecFN_small`) | Already built, but never wired into any composed pipeline -- `XSNuclideLookup`/`XSPipeline` use `Interpolation`, not this | Variable latency, FSM-based, can't accept new work mid-division -- would need the same `Decoupled`-handshake integration work the search engines already got, not a drop-in swap |

## C. Precision: FP32 vs FP16 (and in between)

| Variant | Status | Expected PPA direction |
|---|---|---|
| FP32 (current, everywhere) | Built, baseline | Current area/BRAM footprint |
| FP16 (compute and/or storage) | Not built | Smaller multiplier/adder area, half the grid/XS-data memory footprint, likely higher fMax -- but real precision risk. The paper tried FP16 division and got only a 14% WSE-2 speedup, favoring stochastic interpolation's 65% instead -- worth keeping that result in mind as a prior |
| Custom intermediate widths (e.g. FP24) | Not built | Not an IEEE754 standard width, but the rial library's primitives (`AddFPGeneric`/`MultFPGeneric`/etc.) are already parameterized by `RealSpec` (arbitrary exponent/mantissa widths, not fixed to 16/32/64), so this is cheap to explore on FPGA in a way it wouldn't be on a CPU/GPU with fixed native formats. A sweet-spot candidate between FP32's precision and FP16's area/fMax, worth trying before committing to full FP16 if FP16 alone turns out too lossy |

**FP16 (or FP24) is a specific, concrete lever for the "~30 instances" question in the goal section above**: a fully-systolic design's per-instance area cost grows because `Interpolation`/`XSChannelMAC` get replicated per nuclide instead of shared (see (E)) -- narrower arithmetic directly shrinks each of those replicated copies, which is exactly the kind of optimization that could make the instance count closer to the back-of-envelope target rather than falling well short of it.

## D. Stochastic interpolation (division-free)

| Variant | Status | Expected PPA direction |
|---|---|---|
| Current linear interpolation | Built, baseline | -- |
| Stochastic (sample `s~Uniform(e_low,e_high)` via PRNG, pick `xs_low`/`xs_high` by comparing `e` vs `s`) | Not built -- no PRNG module exists in the repo at all yet | Collapses `XSChannelMAC`'s first 3 of 5 stages (sub, mul, sub) into just a compare+mux -- the paper's single biggest win (65% on WSE-2) *specifically because* it removes FP division from the datapath entirely. Explicitly deferred once already (see `docs/implementation.md`'s design decisions); probably the highest-leverage item on this whole list if the loop is optimizing for area/fMax |

## E. Parallelism / pipelining (throughput, not accuracy or area)

**Is 1 lookup/cycle throughput possible? Yes, built and measured --** the
full systolic pipeline (bottom row below) is done:
`XSNuclideLookupPipelined` (one nuclide, `n_xs` parallel `XSChannelMAC`
instances instead of a shared/streamed one) chained `n_nuclides`-deep into
`XSPipelineSystolic`, wrapped by `XSKernelSystolicAXI` -- now the project's
gwscript top. Verified end to end: Scala/ChiselSim (40 particles streamed
back-to-back, zero gaps, bit-exact), cocotb/Verilator, and real FPGA
hardware (functional correctness confirmed). See `docs/implementation.md`
and `docs/results.md` for the actual module/test/FPGA details.

| Variant | Status | Expected PPA direction |
|---|---|---|
| Sequential FSM, one shared `Interpolation`/`XSChannelMAC` (`XSPipeline`) | Built, baseline | ~13 cycles/nuclide x `n_nuclides` per particle -- far from 1/cycle |
| Partial pipelining: keep the one shared `Interpolation`/`XSChannelMAC` continuously busy across particles/nuclides (no replication) | Not built | Meaningfully closer to 1/cycle without the full `n_nuclides`x area cost, but still bottlenecked by the single shared MAC's own ~12-13 cycle occupancy per nuclide-step -- not literally 1/cycle |
| Full systolic pipeline: one dedicated `Interpolation`+`XSChannelMAC` set *per nuclide* (`XSPipelineSystolic`) | **Built, measured** | True 1 lookup/cycle achieved (confirmed in Scala/cocotb). Real area cost confirmed too: `~23.4K LUTs/nuclide` vs. `XSPipeline`'s projected `~9,475 LUTs/nuclide` (Axis F) -- `n_nuclides`x the `Interpolation`/`XSChannelMAC` instances, not just the search engines, exactly as predicted here |

Channel-level parallelism (the `n_xs` reaction channels within one nuclide)
is part of the same built design: `XSNuclideLookupPipelined` runs all `n_xs`
`XSChannelMAC` instances in parallel, rather than streaming them one at a
time through a shared MAC (which would otherwise cap throughput at 1
particle per `n_xs` cycles regardless of nuclide-level pipelining).

**One of the two open problems below is now fixed; one remains:**

1. **`clkout1_primitive` timing closure -- fixed (2027-01-01).**
   `XSKernelSystolicAXI` was failing timing on this clock on real FPGA
   hardware, stable across three independent builds (~76 MHz against a
   100 MHz target). Root cause, confirmed directly from a real
   `timing_summary.rpt` rather than guessed: `CAMSearch`'s 225-entry
   comparator/priority-encoder tree fed `Interpolation`'s first pipeline
   register combinationally, same cycle, no register in between. Fixed by
   registering `CAMSearch`'s output before it's consumed (one extra cycle
   of latency per nuclide stage, throughput unchanged) -- now closes at
   `~108 MHz` with margin. See `docs/results.md` for the full numbers.
2. **The 1-cycle *core-pipeline* throughput above isn't yet 1-cycle
   *system* throughput.** Getting a particle in and a result out through
   `XSKernelSystolicAXI`'s AXI-Lite register map still costs real overhead:
   `resultQ` (a FIFO of pending results) makes *burst* feeding safe --
   many particles pushed back-to-back, buffered up to `q_len` particles --
   but genuinely *indefinite* throughput is a harder, different problem.
   Draining `n_xs` result words through one 32-bit AXI-Lite port is, on
   average, `n_xs` cycles/particle once continuously busy -- a real
   bandwidth limit, not fixable by deeper buffering (tried: bumping
   `q_len` 256 -> 4096 also broke the real-hardware build, for unrelated
   reasons not yet understood, and was reverted). Likely direction:
   interleaved host-side draining (pop results as they appear instead of
   waiting for a full batch) to decouple total particles processed from
   buffer depth, rather than a wider/parallel output path -- not yet
   designed.

## F. Problem-size scaling

Current defaults (`n_nuclides=6`, `n_gridpoints=225`, `n_xs=5`) vs. the
paper's realistic scale (250 nuclides, 10,000 gridpoints/nuclide, 5
channels). Interacts strongly with (A).

**Important correction**: the paper's own "10,000 gridpoints per nuclide" is
a *global* total across the whole simulated energy range -- not what any
single processing unit actually stores, even on the WSE-2. Per the paper
(p.28-29, UEG discussion): "each row of PEs on a WSE-2 holds only **10**
energy gridpoints per nuclide" once fully energy-decomposed -- the global
10,000 gets spread across ~750-1000 PE rows. So "realistic scale" for a
*single, undecomposed* search engine holding one nuclide's entire range
really does mean `n_gridpoints=10,000` for that engine -- the paper just
never builds it that way on the WSE-2, because of the memory-per-PE
constraint discussed in (A).

**LUT projection at `n_gridpoints=225` (measured, two data points: 1 and 6
nuclides) extrapolated across `n_nuclides`**, fitting
`Total(n) = Fixed + n*PerNuclide`:
- LUTs: `Fixed ~ 19,821`, `PerNuclide ~ 9,475`
- Solving for the V80's full 2,574,208-LUT budget: `n ~ 269.6` nuclides --
  striking that this is close to the paper's 250, but it's at today's small
  `n_gridpoints=225`, and a crude 2-point fit (the per-nuclide mux-select
  logic selecting among `n_nuclides` instances isn't truly constant as `n`
  grows, so the real max is somewhat below 269).
- At realistic `n_gridpoints=10,000` (44x today's), `CAMSearch`'s per-nuclide
  LUT cost should scale roughly proportionally (register-array table +
  comparators + priority-encoder all ~linear in table size):
  `PerNuclide(10,000) ~ 9,475 x 44.4 ~ 421,000` LUTs/nuclide. At the paper's
  full realistic scale (250 nuclides x 10,000 gridpoints simultaneously):
  `Total ~ 19,821 + 250x421,000 ~ 105.3 million LUTs` -- **~41x the entire
  V80's LUT budget.** (This specific number is a rough proportional estimate,
  not a measured one -- nobody's built a `n_gridpoints=10,000` CAM yet -- but
  the direction/magnitude should be trustworthy, since it just reflects
  CAM's inherently O(table size) hardware cost.)
- Conclusion: `CAMSearch` is fine at today's small demo scale, but is off by
  well over an order of magnitude from the paper's realistic problem size on
  a single V80 -- independent of any WSE-2-style decomposition question.
  `BinarySearch`'s `SyncReadMem`-backed (BRAM, not LUT) table structurally
  sidesteps this, which is the main reason it's "likely necessary" in (A),
  not just a comparison point.

## G. Unionized Energy Grid (UEG) -- considered, likely not a live candidate

The paper's GPU-side optimization (one search instead of `n_nuclides`
searches) costs ~2.5 GB of extra memory at realistic scale -- almost
certainly impractical against FPGA BRAM budgets. Recorded here as
"considered and rejected," not an oversight.

## H. Storage compression (decoupled from compute precision)

Distinct from (C): these narrow *storage* width only, widening back to full
FP32 right before `Interpolation`/`XSChannelMAC`, rather than computing in
reduced precision. Motivated directly by (F): even once `BinarySearch`
solves the *LUT* problem at realistic scale via its BRAM-backed table, the
raw dataset size at 250 nuclides x 10,000 gridpoints (~60 MB) is still worth
narrowing down as an on-chip memory *capacity* question, independent of
compute precision risk.

| Variant | Status | Expected PPA direction |
|---|---|---|
| Reduced-width storage (e.g. FP16/FP24 in BRAM, widened to FP32 for compute) | Not built | Shrinks BRAM footprint without touching compute precision/accuracy at all -- the strongest candidate, since it sidesteps (C)'s precision-risk debate entirely |
| Delta/differential encoding for the energy grids | Not built | Each nuclide's grid is sorted (monotonically increasing) -- the classic setup for storing deltas between consecutive entries instead of absolute values, potentially fewer bits/entry. Only helps the search *table* memory, not the reaction-channel XS data (no such ordering structure there) |
| Dictionary/redundancy-based compression of XS reaction-channel data | Not built, **and not really testable with current methodology** | Only pays off if there's real statistical structure/redundancy in the data -- our test data is randomly generated (matching the paper's own synthetic-data approach), and random data compresses poorly by construction. Would need real physics cross-section data to meaningfully evaluate, not a near-term candidate |
