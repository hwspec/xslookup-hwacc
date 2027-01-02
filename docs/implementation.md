# xslookup-hwacc: implementation notes

Chisel/RTL hardware that accelerates the Monte Carlo cross-section (XS)
lookup kernel from XSBench-style neutron transport codes. Per particle
energy `e`, for every nuclide `n`, for every reaction channel `r`:

```
lower = search(energy_grid[n], e)                   # find bounding gridpoints
f = (e_higher - e) / (e_higher - e_lower)            # interpolation factor
macro_xs[r] += density[n] * (xs_higher - f*(xs_higher - xs_lower))
```

This is **Algorithm 1** of the related publication (Tramm, Allen, Yoshii,
Siegel, Wilson, "Efficient Algorithms for Monte Carlo Particle Transport on
AI Accelerator Hardware",
https://www.sciencedirect.com/science/article/pii/S0167819125000444) -- the
per-particle compute kernel, which this repo implements in full. The
paper's Sections 3-5 (a Cerebras WSE-2-specific scheme for decomposing that
computation across its ~750,000-PE 2D grid: energy-band sorting, round-robin
accumulation, diffusion-based load balancing, tiling) are **out of scope**:
that machinery solves a no-off-chip-memory, 48kB-per-PE constraint the V80
doesn't have (centrally-addressable BRAM, HBM/DDR off-chip). See
`docs/design-space.md` Axis A for where the *idea* (decomposing one big
table) still transfers -- just via direct addressing, not particle
migration.

This repo is built around two resource-usage comparisons:
1. **Energy-grid lookup**: binary search vs. CAM-style parallel search.
2. **Interpolation**: division vs. reciprocal-estimate approximation.

Successor to an earlier exploration (`xsbench-chisel`); core kernel modules
carried over mostly unchanged.

For verification status, test results, and FPGA resource/timing numbers,
see [docs/results.md](results.md). For the design-choice space (precision,
interpolation method, problem-size scaling, compression, etc.) and what's
still open, see [docs/design-space.md](design-space.md). This file covers
architecture and design rationale only.

## Repo layout

- `src/main/scala/xs/` -- the kernel hardware modules (see below).
- `src/main/scala/common/GenVerilog.scala` -- Verilog emission helper used by
  the kernel modules' standalone drivers.
- `src/test/scala/xs/` -- ChiselSim/scalatest specs for the kernel modules,
  plus FP bit-twiddling test utilities (`FPBigIntUtil.scala`, `RialUtil.scala`).
- `rial-tmpfix/` (git submodule, https://github.com/hwspec/rial-tmpfix.git) --
  generic real-number arithmetic library (adders/multipliers, polynomial
  reciprocal/etc. "math functions"), used by `Interpolation`. Pulled in as an
  `unmanagedSourceDirectory` in `build.sbt`, not a published binary dependency.
- `berkeley-hardfloat/` (git submodule, ucb-bar/berkeley-hardfloat) -- IEEE754
  recoded-format FP primitives (`AddRecFN`, `DivSqrtRecFN_small`), used by
  `InterpolationWithHardFloat`. Same unmanaged-source setup.

## Build setup

- `build.sbt`: Scala 2.13.18, Chisel `7.13.0`, `project/build.properties` sbt.
  `build.mill` also exists and is kept in sync (mill is the driver actually
  used day to day; sbt remains for `gwscript`'s `rtlgen` stage).
- No `chiseltest` dependency; tests use the `chisel3.simulator.ChiselSim`
  trait + `scalatest` `AnyFlatSpec`.
- `rial-tmpfix` and `berkeley-hardfloat` sources are compiled directly as part
  of this project's `Compile` scope rather than resolved as artifacts.

## Current architecture: the systolic pipeline

`XSKernelSystolicAXI` is the project's `chiseltop`/gwscript top: a
fully-pipelined, 1-input/cycle multi-nuclide pipeline.

```
XSKernelSystolicAXI (AXI-Lite host interface: inQ/resultQ/outQ, elapsedCycles_r)
  -> XSPipelineSystolic (systolic chain, n_nuclides stages, no FIFOs between them)
       -> XSNuclideLookupPipelined  x n_nuclides   (one stage per nuclide)
            CAMSearch -> [register, timing fix] -> XSChannelData
                                                 -> Interpolation
                                                 -> XSChannelMAC x n_xs (parallel)
```

Accepts a new particle energy and emits a finished `macro_xs` vector every
single cycle, for the whole material -- not just one nuclide -- after an
initial `n_nuclides x totalLatency` cycles of pipeline fill (`totalLatency
= 9` per stage). See `docs/design-space.md` Axis E and `docs/results.md` for
the throughput/area/timing numbers, including the 2027-01-01 timing fix.

### `XSNuclideLookupPipelined.scala`

One nuclide's stage. Pure feed-forward datapath, no FSM, no stalls: accepts
a new energy every cycle, emits this nuclide's `macro_xs` contribution every
cycle, `totalLatency` cycles later. All `n_xs` reaction channels run in
parallel through `n_xs` instances of `XSChannelMAC` (not streamed through one
shared MAC, which would otherwise cap throughput at 1 particle per `n_xs`
cycles).

Requires `CAMSearch` specifically, not `BinarySearch`: the whole stage works
because `CAMSearch` is purely combinational (a new key produces a valid
result the same cycle, unconditionally) -- `BinarySearch` is FSM-based for
the duration of a search and can't accept a new key every cycle without
first being redesigned into a genuinely pipelined search engine (see
`docs/design-space.md` Axis A, "pipelined BinarySearch").

`io.accIn`/`io.out.bits` follow a "presented at T=0, delayed internally"
convention (same as `density`), so a caller can feed the previous stage's
output straight into the next stage's `accIn` with no extra delay of its
own -- see `XSPipelineSystolic` below.

**Timing fix (2027-01-01)**: `CAMSearch`'s output used to feed
`Interpolation` combinationally, same cycle, no register in between. A real
Vivado `timing_summary.rpt` (copied from the remote FPGA build host) showed
this was the dominant cause of `clkout1_primitive` TIMING NOT MET on
`XSKernelSystolicAXI`: every worst violated path was a variant of
`CAMSearch`'s 225-entry comparator/priority-encoder tree landing directly in
`Interpolation`'s first pipeline register in one 10ns cycle (37-41 logic
levels, 13.474ns data path delay). Fixed by registering `CAMSearch`'s
output (`searchRegLatency = 1` cycle) before it's consumed by
`Interpolation`/`XSChannelData`, and delaying the energy pass-through by the
same cycle to stay aligned -- `totalLatency` went from 8 to 9 as a result
(throughput unchanged, still 1/cycle). Confirmed on real FPGA hardware:
`clkout1_primitive` now closes with margin (`+0.740 ns`, `~108.0 MHz`).

### `XSPipelineSystolic.scala`

Chains `n_nuclides` `XSNuclideLookupPipelined` stages. No FIFOs needed
between them: every stage has the same fixed latency and nothing stalls, so
a downstream stage's `io.in.valid` is wired directly from the upstream
stage's `io.out.valid`; only the pass-through energy needs its own register
delay chain (the accumulator needs none, since each stage already delays it
internally). Total latency is `n_nuclides x totalLatency` cycles; throughput
is still exactly 1 lookup/cycle for the whole material. Only the search
engine and `XSChannelData` are replicated per nuclide -- `Interpolation`/
`XSChannelMAC` are *not* shared here (unlike the superseded `XSPipeline`
below), which is the real area cost of this design (see `docs/design-space.md`
Axis E/F).

### `XSKernelSystolicAXI.scala`

AXI-Lite wrapper. Same register-map shape as the superseded `XSKernelAXI`
(flattened-offset `fillDensity_w`/`fillGrid_w`/`fillXsData_w` decode is
identical); no `useCAM` flag, since this architecture requires `CAMSearch`.

- `resultQ` -- a FIFO of pending `Vec(n_xs)` result vectors sitting between
  `dut.io.out` and the word-at-a-time `outQ` drain. `XSPipelineSystolic` has
  no backpressure (`io.out.valid` is a fixed-latency pulse independent of
  `io.out.ready`), so without this, a result completing while a previous one
  was still draining would be silently dropped -- safe only for one particle
  in flight at a time. `resultQ` makes *burst* feeding (many particles
  pushed back-to-back via `pushInQ_w`, then one `startFeed_w`, no polling in
  between) safe, up to `q_len` particles buffered.
- `elapsedCycles_r` -- a hardware-only elapsed-cycle measurement, re-armed on
  every `startFeed_w` write and driven entirely by `dut.io.in`/`dut.io.out`'s
  own valid/ready signals (freezes once every particle fed since the arm has
  both been accepted and completed). Replaced an earlier, wrong design (a
  free-running counter read before/after over AXI-Lite): on real FPGA
  hardware that measured ~240x the cocotb/Verilator number for the same
  test, because every AXI-Lite register access is a real host/PCIe round
  trip on hardware but free in simulation -- it was measuring host/driver
  latency, not the DUT.
- `q_len` (shared depth for `inQ`/`outQ`/`resultQ`) bounds max burst size at
  `q_len / n_xs` particles under the current "push all, poll until every
  word is ready, then drain all" host pattern -- `outQ` is the binding
  constraint, not `inQ`/`resultQ`. Briefly bumped 256 -> 4096 to test larger
  bursts; broke the real-hardware build (`.xsa`/hardware-handoff generation
  failure, mechanism not understood) for no measurable resource/timing
  benefit, so reverted back to 256. Sustaining genuinely continuous (not
  just burst-sized) feeding is the current open item -- see `docs/results.md`.

## Shared primitives

Used by both the current systolic pipeline and the superseded sequential one
below.

### `CAMSearch.scala`
Fully combinational, single-cycle search: the whole table is compared in
parallel every cycle, no FSM. `camReg: Vec[UInt]` (225 entries by default),
`writeCam`/`readCam` control signals so the table can be loaded and read
back. `matchVec = camReg.map(_ > in.bits)` combined with `PriorityEncoder`
to find the first entry greater than the key, boundary-adjusted at the
table's ends. Result (`CAMRes`): `found` (hardwired `true`), `pos`, `data`,
`dataHigh` (`camReg(idx+1)`, always in-bounds) -- the same shape as `BSRes`,
so a caller can treat either engine's result identically. `CAMSearchFP`
instantiates one `FPComparatorLT` per table entry instead of a bare `<`,
operating on packed FP32 bit patterns; `CAMSearchFPNoSign` is a cheaper
variant for non-negative-only data, still on the older write-only interface.
O(`n_gridpoints`) comparators per nuclide, register-array table (never
infers Block RAM) -- area scales badly with grid size, latency doesn't.

### `BinarySearch.scala`
`Decoupled` in/out FSM. Table is a `SyncReadMem(n_entries, UInt)` loaded
externally. Initializes `left=0, right=n_entries-1`, repeatedly narrows the
interval via `mid = left + (right-left)>>1` and one comparison per clock,
until `pos=left` is the lower-bound result (`BSRes`: `found`/`pos`/`data`/
`dataHigh`). ~`log2(n_entries)` cycles, not perfectly fixed. `BinarySearchFP`
is structurally identical but compares packed FP32 bit patterns via
`FPComparatorGT` instead of raw integers. O(1) comparator reused, `SyncReadMem`
table (infers Block RAM at realistic sizes) -- small footprint, sequential
latency. Kept and maintained purely as the comparison point for the
"energy-grid lookup" study; not used by the current systolic pipeline (which
requires `CAMSearch`'s combinational property) or by the superseded
sequential pipeline's default config (`useCAM=true`).

### `Interpolation.scala`
`Interpolation` computes `y = (h-e)/(h-l)` using the **rial** library: two
`AddFPGeneric` subtractors, `rial.math.MathFunctions`' 2nd-order polynomial
reciprocal estimate, and a final `MultFPGeneric` multiply. Fixed 3-cycle
latency, 1 input/cycle throughput, plain `RegNext` pipeline stages (no
`Decoupled`/FSM). `InterpolationWithHardFloat` computes the same formula
using Berkeley hardfloat's `DivSqrtRecFN_small` for real division -- explicit
FSM, `Decoupled` in/out, variable latency, never wired into the composed
pipeline. `InterpolationWithCFG` is an unimplemented stub.

**Precision note**: the reciprocal estimate is an *approximation* of
division, not exact division. Every test up through a 4-nuclide
chained-accumulation case matched a Scala-float (exact-division) reference
bit-for-bit -- a property of those specific operand values, not a guarantee.
With 6+ real chained `accIn`/`accOut` accumulations and varied operand
magnitudes, the approximation's inherent ~1-2 ULP error becomes visible for
several (nuclide, channel) combinations -- hence the 4-ULP tolerance used by
multi-nuclide tests instead of exact equality. Not a correctness bug; the
known cost of trading exact division for reciprocal-estimate speed. Worth
watching as nuclide counts grow toward the paper's realistic 250 (more
chained accumulations, more chances to surface), though the magnitude itself
isn't expected to grow.

### `XSChannelData.scala`
Per-nuclide reaction-channel cross-section data store -- separate from the
energy-grid tables inside `BinarySearch`/`CAMSearch`, which only store
search keys. One `SyncReadMem(n_gridpoints, Vec(n_xs, UInt))`: one row per
gridpoint holding all `n_xs` channel values together, so a single read
returns every channel's value for that gridpoint in one cycle. Write-load
port is addressed by separate gridpoint/channel fields (not a flattened
index), avoiding an in-RTL divider since `n_xs` isn't a power of 2. Two
independent read ports (`pos`/`pos+1`) feed `xs_lower`/`xs_higher` for every
channel at once.

### `XSChannelMAC.scala`
Pipelined interpolate + accumulate for one reaction channel:
`xs_interp = xs_higher - f*(xs_higher-xs_lower)`;
`accOut = accIn + density*xs_interp`. 5-stage pipeline (sub, mul, sub, mul,
accumulate), one `AddFPGeneric`/`MultFPGeneric` op per stage with a register
between *every* stage (the single-op-per-cycle discipline that determines
fMax). Fixed 5-cycle latency, 1-input/cycle throughput. No internal
per-channel state: `accIn`/`accOut` stream the running total in and out --
the caller owns the actual accumulator registers, keeping this module a
stateless, reusable pipelined ALU.

### `FPComparator.scala`
IEEE754-shaped FP32 comparators operating on raw packed `UInt` bit patterns
(no hardfloat recoding). `FPComparatorLT`/`FPComparatorGT` are the versions
used elsewhere (sign/exp/mantissa sliced directly, no submodules, cheap to
instantiate many of, e.g. once per `CAMSearchFP` table entry);
`FPComparatorLTNoSign` skips sign handling for non-negative-only data.

### `common/GenVerilog.scala`
Thin wrapper around `circt.stage.ChiselStage.emitSystemVerilogFile`. Each
kernel module's `object X extends App { GenVerilog.generate(new X(...)) }`
driver writes SystemVerilog to `generated/<ModuleName>.sv`.

### `SRAMtest.scala`
Standalone `SyncReadMem` microbenchmark, used only to get a yosys baseline
gate/LUT count for the memory primitive itself, independent of search logic.

## Design rationale

- **`CAMSearch` is the systolic pipeline's search engine**, not
  `BinarySearch`: per-nuclide tables are small enough (default 225 entries)
  that CAM's one-comparator-per-entry cost is acceptable, and only
  `CAMSearch`'s purely-combinational property supports the no-stall,
  1-input/cycle architecture. A `useCAM: Boolean` constructor parameter
  (resolved at Chisel elaboration time -- a Scala `if`/`else`, not a runtime
  mux, so the unused engine costs zero area) selects between the two engines
  in the superseded sequential pipeline, where both are viable; a more
  general `searchEngineGen: () => Module` factory was considered and
  rejected, since it only pays for itself across 3+ interchangeable variants
  and the actual plan is a fixed two-way comparison.
- **`BSRes`/`CAMRes` share a `dataHigh: UInt` field** (the table entry
  immediately above `pos`, populated by one extra always-in-bounds read) --
  a small, additive change giving a de facto common "lookup engine" result
  shape without introducing an unused trait/interface layer for a fixed
  two-way comparison.
- **The rial-based `Interpolation`** (reciprocal estimate, not exact
  division) is used for the interpolation factor everywhere in the composed
  pipelines; `InterpolationWithHardFloat` exists but was never wired in.
- **Linear interpolation only, for now.** The paper's division-free
  "stochastic interpolation" (sample a point uniformly between the two
  bounding gridpoints via a PRNG, pick whichever side the particle's energy
  falls on) was the single biggest speedup they found (65%) and is
  attractive for FPGA since it removes floating-point division from the
  datapath entirely -- deliberately deferred to a follow-on phase; see
  `docs/design-space.md` Axis D.
- **Resident per-nuclide, not reloaded.** Each nuclide gets its own resident
  (search engine, `XSChannelData`) pair, with no reload between nuclides --
  avoiding the reload/data-movement overhead the WSE-2 paper found expensive
  at scale, from the start, at the cost of more area than a single
  reswapped engine would use.
- **Default sizing** (`n_nuclides=6`, `n_gridpoints=225`, `n_xs=5`) reuses
  `src/test/scala/xs/minixs.scala`'s existing parameters, as Chisel
  constructor parameters so the design can scale up later (e.g. toward the
  paper's 250 nuclides / 10,000 gridpoints -- see `docs/design-space.md`
  Axis F for why that's a much harder jump than it sounds) without a
  redesign.
- **Built sequential first, then systolic.** The repo deliberately built and
  fully verified (Scala/ChiselSim, cocotb/Verilator, real FPGA hardware) the
  simpler, one-shared-datapath sequential FSM pipeline before attempting the
  fully-pipelined systolic one -- one small, independently-testable piece at
  a time, each verified with `mill test`/`sbt test` before the next.

## Superseded: the sequential pipeline

Kept only as the throughput-poor, more area-efficient comparison baseline
(`docs/design-space.md` Axis E) -- not the active gwscript top, but each
stage below was, in turn, before being superseded by the next.

- **`XSAXI.scala`** -- wraps `CAMSearch` alone (search only, no
  interpolation/accumulation). The project's `chiseltop`/gwscript top
  through 2026-12-15, confirmed on real FPGA hardware (AMD Alveo V80 w/
  AVED). Bootstrapping this required adding `gwtests/xs.py` (a minimal
  `TargetBridge(COCOTB_Bridge)` subclass) -- without it, `Makefile.gw`'s
  `fpga_tb_%.py: tb_%.py $(BRIDGEBN).py` pattern rule silently drops itself
  and reports a misleading `no rule to make target 'hw_xs'` instead of
  naming the missing file. Still exists and passes as a Scala-level test.
- **`XSNuclideLookup.scala`** -- single-nuclide, single-particle-at-a-time
  FSM wiring `CAMSearch`/`BinarySearch`, `XSChannelData`, `Interpolation`,
  and `XSChannelMAC` together for the first time (`useCAM` picks the search
  engine, same elaboration-time dispatch as above). 5 states: `sIdle ->
  sSearch -> sInterpWait -> sChannelLoop -> sOutput`. **Race condition found
  and fixed**: the search-engine request (`in.valid`) was initially held
  asserted for the *entire* wait, not just until accepted -- harmless for
  `CAMSearch` (always ready, completes same cycle), but for `BinarySearch`
  the still-asserted request got spuriously re-accepted the instant its FSM
  went idle again, corrupting state for the next particle. Fixed with a
  one-shot request latch that drops `in.valid` as soon as it's accepted --
  the same pattern matters for any `Decoupled` search-engine request.
- **`XSNuclideLookupAXI.scala`** -- AXI-Lite wrapper, gwscript top
  2026-12-19/20. `fillGrid_w`/`fillXsData_w` are write-only (no generic
  read-back: `BinarySearch` has none, and `XSChannelData`'s read ports are
  already driven internally); a completed particle's `Vec(n_xs)` result is
  drained into `outQ` one word per cycle. A latent `brespReg`/`bresp`-wire
  mixup (present in `XSAXI.scala`, inherited from the same copied pattern)
  was avoided here: writing `bresp := SLVERR.U` for unmapped addresses, not
  `brespReg` directly, since an unconditional `brespReg := bresp` right
  after would otherwise silently override it back to `OKAY`.
- **`XSPipeline.scala`** -- extends the FSM with an outer `n_nuclides` loop.
  **Only one `Interpolation` and one `XSChannelMAC` instance, shared/
  time-multiplexed across all nuclides** -- the key structural difference
  from the systolic pipeline above, where every nuclide gets its own. Only
  the search engine and `XSChannelData` scale with `n_nuclides` here.
  `density` is a loadable `n_nuclides`-wide register file. Each nuclide's
  contribution chains into the next via `XSChannelMAC`'s `accIn`/`accOut`.
  Surfaced the `Interpolation` reciprocal-estimate precision note above.
- **`XSKernelAXI.scala`** -- AXI-Lite wrapper, gwscript top until superseded
  by `XSKernelSystolicAXI`. `fillDensity_w`/`fillGrid_w`/`fillXsData_w`
  addressed as a single flattened offset across all `n_nuclides`, decoded
  via division/modulo (load-time-only logic). Verified through cocotb/
  Verilator; **never run on real FPGA hardware** (deprioritized once the
  systolic pipeline became the throughput-first focus).

`.gwconfig`/`gwtests/xs.mk`'s single-`chiseltop` setup means each of these
four transitions (`XSAXI` -> `XSNuclideLookupAXI` -> `XSKernelAXI` ->
`XSKernelSystolicAXI`) was a "replace," not "run side by side" -- the lowest-
risk option each time, since the superseded top just lives on as a
Scala-level test, same pattern every time.

## Tests

`src/test/scala/xs/` -- see [docs/results.md](results.md) for the current
list of specs, what each covers, and pass/fail status (16 suites, all
passing as of this writing). Run with `mill test`/`sbt test`;
CI (`.github/workflows/test.yml`) does the same on Ubuntu with Verilator.
