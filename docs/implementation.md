# xslookup-hwacc: implementation notes

Chisel/RTL hardware building blocks (search, interpolation) that accelerate
the cross-section (XS) lookup kernel from Monte Carlo neutron transport codes
(XSBench). This is the successor/active repo to an earlier exploration
(`xsbench-chisel`); the core kernel modules are carried over largely
unchanged.

The kernel being modeled, per particle energy `e` against a nuclide's sorted
energy grid, per reaction channel `xs`:

```
lower_index = binary_search(energy_grid, e)        # find lower bound
f = (e_higher - e) / (e_higher - e_lower)            # interpolation factor
macro_xs[xs] += density * (xs_higher - f * (xs_higher - xs_lower))
```

Two resource-usage comparisons this repo is built around:
1. **Energy-grid lookup**: binary search vs. CAM-style parallel search.
2. **Interpolation**: division vs. Newton-Raphson reciprocal estimate.

Related publication: https://www.sciencedirect.com/science/article/pii/S0167819125000444

## Repo layout

- `src/main/scala/xs/` -- the kernel hardware modules (see below).
- `src/main/scala/common/GenVerilog.scala` -- Verilog emission helper used by
  the kernel modules' standalone drivers.
- `src/test/scala/xs/` -- ChiselSim/scalatest specs for the kernel modules,
  plus FP bit-twiddling test utilities.
- `rial-tmpfix/` (git submodule, https://github.com/hwspec/rial-tmpfix.git) --
  generic real-number arithmetic library (adders/multipliers, polynomial
  reciprocal/etc. "math functions"), used by `Interpolation`. Pulled in as an
  `unmanagedSourceDirectory` in `build.sbt`, not a published binary dependency.
- `berkeley-hardfloat/` (git submodule, ucb-bar/berkeley-hardfloat) -- IEEE754
  recoded-format FP primitives (`AddRecFN`, `DivSqrtRecFN_small`), used by
  `InterpolationWithHardFloat`. Same unmanaged-source setup.

## Build setup

- `build.sbt`: Scala 2.13.18, Chisel `7.13.0`, `project/build.properties` sbt.
- No `chiseltest` dependency; tests use the `chisel3.simulator.ChiselSim`
  trait + `scalatest` `AnyFlatSpec`.
- `rial-tmpfix` and `berkeley-hardfloat` sources are compiled directly as part
  of this project's `Compile` scope rather than resolved as artifacts.

## Kernel hardware modules (`src/main/scala/xs/`)

### `FPComparator.scala`
IEEE754-shaped single-precision comparators, parameterized by `expW`/`sigW`
(FP32 widths 8/23 passed explicitly at call sites). Operate on raw packed
`UInt` bit patterns (sign in MSB, no hardfloat recoding).

- `UnpackFP` -- splits a packed FP bit pattern into sign/exp/mantissa.
- `FPComparator` -- `out_equal`/`out_greater`, built from two `UnpackFP`
  submodules.
- `FPComparatorLTV0` -- first less-than attempt, also via `UnpackFP` submodules.
- `FPComparatorLT` / `FPComparatorGT` -- the versions actually used elsewhere;
  sign/exp/mantissa are sliced directly from the input bits (no submodules),
  cheaper to instantiate many of.
- `FPComparatorLTNoSign` -- like `FPComparatorLT` but skips sign handling
  entirely (valid only when both operands are non-negative, e.g. XS data);
  used by `CAMSearchFPNoSign` to shave gates.

### `BinarySearch.scala`
- `BinarySearch(n_entries=225, expW=8, sigW=23)` -- `Decoupled` in/out FSM.
  Table is a `SyncReadMem(n_entries, UInt)` loaded externally via
  `we_table`/`addr_table`/`data_table`. On a new request it initializes
  `left=0, right=n_entries-1`, repeatedly computes `mid = left + (right-left)>>1`,
  reads `mem(mid)`, and narrows the interval using plain `UInt` `>` comparison
  until `right <= left+1`, at which point `pos=left` is the lower-bound result
  (`found`, `pos`, `data`, `dataHigh` returned via `BSRes` -- `dataHigh` is
  `table(pos+1)`, one extra always-in-bounds read, added for interpolation).
  One comparison step per clock (~`log2(n_entries)` cycles, though not
  perfectly fixed -- see `XSNuclideLookup.scala` below for why that matters).
- `BinarySearchFP` -- structurally identical FSM, but the `rightReg > leftReg+1`
  and `readdata > keyReg` comparisons are replaced with two `FPComparatorGT`
  instances, so the search operates on packed FP32 bit patterns instead of
  raw integers.
- Both have `App` drivers (`BinarySearchDriver`, `BinarySearchFPDriver`) that
  call `GenVerilog.generate`.

### `CAMSearch.scala`
Fully combinational / single-cycle alternative to binary search: the whole
table is compared in parallel every cycle, no FSM.

- `CAMSearch` -- `camReg: Vec[UInt]` (225 entries), with separate `writeCam`
  and `readCam` control signals (`camaddr`/`camWData` write, `camaddr`/
  `camRData` read) so the table can be both loaded and read back.
  `matchVec = camReg.map(_ > in.bits)` (integer `<` against the key) combined
  with `PriorityEncoder` to find the first entry greater than the key, then
  `idx` is adjusted at the boundaries (below first entry -> 0, above last
  entry -> `n_entries-2`, otherwise `matchIndex-1`). Result (`CAMRes`) is
  `found` (hardwired `true`, since a combinational CAM comparison never
  fails), `pos`, `data`, `dataHigh` (`camReg(idx+1)`, always in-bounds) --
  the same shape as `BSRes`, so a caller can treat either engine's result
  identically.
- `CAMSearchFP` -- same idea, but instantiates one `FPComparatorLT` *per table
  entry* (225 separate comparator modules) instead of a bare `<`; also has
  `writeCam`/`readCam`.
- `CAMSearchFPNoSign` -- identical to `CAMSearchFP` but uses
  `FPComparatorLTNoSign` (cheaper per-entry comparator since XS energy values
  are always non-negative); still uses the older single `updateCam`/`camdata`
  write-only interface.
- This is the "CAM-based search" side of comparison #1: single-cycle latency
  at the cost of one comparator per table row, vs. binary search's small
  footprint but ~`log2(n_entries)` sequential cycles.

### `Interpolation.scala`
Three variants of `y = (h - e) / (h - l)` (the interpolation factor `f` in the
kernel formula above):

- `Interpolation` -- uses the **rial** library: two `AddFPGeneric` subtractors
  (`h - e`, `h - l`, via XOR-flipping the sign bit of `e`/`l` and adding),
  `rial.math.MathFunctions` configured with `fncfg = MathFuncConfig(Seq(Reciprocal))`
  (2nd-order polynomial reciprocal estimate, 8-bit address width, 3 extra
  bits) applied to `h - l`, and a final `MultFPGeneric` multiply. Fixed
  3-cycle latency, 1 input/cycle throughput -- a straight-through pipeline
  using plain `RegNext` stages, no `Decoupled`/FSM. This is the "reciprocal
  estimate" side of comparison #2.
- `InterpolationWithHardFloat` -- same formula using Berkeley hardfloat:
  `AddRecFN` x2 for the subtractions (recoded-format, via `recFNFromFN`) and
  `DivSqrtRecFN_small` for the actual division. Explicit FSM
  (`sIdle -> sSub2Div -> sDiv -> sDone`) with `Decoupled` in/out, polls
  `divm.io.outValid_div`, with a 30-cycle timeout counter as a fallback exit
  from `sDiv`. Variable latency depending on the divider. This is the "real
  division" side of comparison #2.
- `InterpolationWithCFG` -- empty placeholder module (`io.in.ready := true`,
  `io.out.valid := true`, no actual computation); not implemented.
- `IEEEBits` -- small helper mapping total bit-width (16/32/64/128) to
  (exponent, mantissa) widths for hardfloat's recoded-format calls.
- **Precision note (found via `XSPipelineSpec`)**: `Interpolation`'s
  reciprocal estimate is an *approximation* of division, not exact division.
  Every test up through `XSChannelMACSpec`'s 4-nuclide chained-accumulation
  case happened to match a Scala-float (exact-division) reference bit-for-bit
  -- that was a property of those specific operand values, not a guarantee.
  With 6 real chained `accIn`/`accOut` accumulations in `XSPipelineSpec` and
  different operand magnitudes, the approximation's inherent ~1-2 ULP error
  becomes visible for several (nuclide, channel) combinations. Worth keeping
  in mind for the realistic problem size (the paper's 250 nuclides) -- more
  chained accumulations means more opportunities for this to surface, though
  the magnitude stays tiny (1-2 ULP, not a correctness-affecting bug) and is
  the known cost of trading exact division for reciprocal-estimate speed.

### `SRAMtest.scala`
Standalone `SyncReadMem` microbenchmark (default 225 entries, self-initializing
with `i -> i`), used purely to get a yosys baseline gate/LUT count for the
memory primitive itself, independent of the search logic.

### `XSChannelData.scala`
Per-nuclide reaction-channel cross section data store -- the hardware
equivalent of one nuclide's slice of the reference kernel's
`nuclide_xs_data[n_nuclides][n_gridpoints][n_xs]` array (completely separate
from the energy-grid tables inside `BinarySearch`/`CAMSearch`, which only
store the search keys).

- `XSChannelData(n_gridpoints=225, n_xs=5, expW=8, sigW=23)` -- one
  `SyncReadMem(n_gridpoints, Vec(n_xs, UInt))`: one row per gridpoint holding
  all `n_xs` channel values together (matching the reference array's layout,
  where the channel dimension is fastest-varying), so a single read returns
  every channel's value for that gridpoint in one cycle.
- Write-load port is one word at a time, addressed by separate
  `waddrGridpoint`/`waddrChannel` fields (not a flattened index) via a
  masked `SyncReadMem.write`, avoiding the need for an in-RTL divider to
  split a combined address since `n_xs` isn't a power of 2.
- Two independent read ports (`raddrLow`/`rowLow`, `raddrHigh`/`rowHigh`),
  each returning the full `n_xs`-wide row -- meant to be driven with a search
  engine's `pos`/`pos+1` (see `dataHigh` below) to fetch `xs_lower`/
  `xs_higher` for every reaction channel at once.
- Multiple nuclides are modeled by instantiating this module once per
  nuclide (not yet done -- see "Planned: complete XS lookup pipeline" below).

### `XSChannelMAC.scala`
Pipelined interpolate + accumulate for one reaction channel -- the new
arithmetic the reference kernel's inner loop needs that nothing else in the
repo computes: `Interpolation` stops at producing `f`.

```
xs_interp = xs_higher - f * (xs_higher - xs_lower)
accOut    = accIn + density * xs_interp
```

- `XSChannelMAC(bw=32)` -- 5-stage pipeline (sub, mul, sub, mul, accumulate),
  one `rial.arith.AddFPGeneric`/`MultFPGeneric` op per stage (same
  primitives `Interpolation.scala` uses), with a register between *every*
  stage -- mirroring `Interpolation.scala`'s own register-balancing style
  rather than chaining all 5 FP ops combinationally in one cycle. That
  single-op-per-cycle discipline is what determines fMax; it's unrelated to
  which module conceptually "owns" a register. Every side-input that meets
  a later stage (`f`, `xs_higher`, `density`, `accIn`) is delayed by exactly
  as many registers as its partner, so nothing arrives early or late.
- Fixed 5-cycle latency, 1-input/cycle throughput (new inputs can be
  presented every cycle; nothing stalls).
- No internal per-channel state: `accIn`/`accOut` stream the running total
  in and out -- the caller (`XSPipeline`) owns the actual per-channel
  accumulator registers and feeds/captures them. Keeps this module a
  stateless, reusable pipelined ALU rather than tying it to a specific
  `n_xs`.

### `XSNuclideLookup.scala`
Single-nuclide lookup pipeline -- the first point `CAMSearch`/`BinarySearch`,
`XSChannelData`, `Interpolation`, and `XSChannelMAC` (all built and tested
independently) actually get wired together into a working path. Scope: one
nuclide, one particle at a time -- `density` is a plain externally-held input
rather than a loadable register, since there's only one nuclide here.
`n_nuclides` of these, chained via `XSChannelMAC`'s `accIn`/`accOut`, is
`XSPipeline` (planned, not yet built).

- `XSNuclideLookup(n_gridpoints=225, n_xs=5, expW=8, sigW=23, useCAM=true)`
  -- `useCAM` picks `CAMSearch` (default) or `BinarySearch` at Chisel
  elaboration time (a Scala `if`/`else`, not a runtime mux -- the unused
  engine costs zero area in the generated hardware).
- 5-state FSM: `sIdle` (accept a particle) -> `sSearch` (drive the search
  engine, wait on its `Decoupled` handshake) -> `sInterpWait` (fixed 3-cycle
  wait for `Interpolation`'s `f`) -> `sChannelLoop` (stream the `n_xs`
  channels through `XSChannelMAC`, `accIn=0`) -> `sOutput`. The search stage
  is handshake-driven rather than a hardcoded cycle count specifically
  because `BinarySearch`'s latency isn't perfectly fixed (see
  `BinarySearch.scala` above) -- the same wait logic works unmodified for
  both engines.
- `Interpolation`'s and `XSChannelMAC`'s outputs are referenced directly
  once their inputs have been held stable long enough, rather than captured
  into extra registers -- both are "stable-in, valid-out-after-N-cycles,
  stays-valid-while-stable" blocks, not one-shot latches.
- **A real race condition found and fixed while building this**: the
  search-engine request (`in.valid`) was initially held asserted for the
  *entire* wait, not just until accepted. Harmless for `CAMSearch` (always
  `ready`, completes same cycle), but for `BinarySearch`: the moment its
  search finishes, `insearchReg` clears and `io.in.ready` goes true again
  on the *same cycle* `io.out.valid` first fires -- so the still-asserted
  request got spuriously re-accepted right as the result was being read,
  corrupting `BinarySearch`'s state for the next particle. Symptom: the
  `useCAM=true` test passed first try; `useCAM=false` produced `Infinity`
  starting from the *second* particle (the first one happened to still be
  using a clean module instance). Fixed with a one-shot request latch
  (`reqSentReg`) that drops `in.valid` as soon as it's accepted. Worth
  remembering for `XSPipeline`: the same pattern (don't hold a Decoupled
  request asserted past acceptance) applies to each of its `n_nuclides`
  search-engine instances too.

### `XSNuclideLookupAXI.scala`
AXI-Lite wrapper around `XSNuclideLookup` (not the not-yet-built, multi-nuclide
`XSPipeline`) -- mirrors `XSAXI.scala`'s register-map conventions (const/git-hash
id regs, soft reset, `inQ`/`outQ` push/pop + start-feed trigger). This is the
project's current `chiseltop` (`.gwconfig`) and `gwtests/xs.mk`'s
`HWMODULENAME`, replacing `XSAXI` there -- see "Known state" below for what
that means for `XSAXI`.

- `density_rw` -- a plain read/write register the wrapper owns directly (not
  reading through to any submodule state), since there's only one nuclide.
- `fillGrid_w`/`fillXsData_w` -- MMIO load regions for the energy grid and XS
  reaction-channel data, **write-only** (unlike `XSAXI`'s `fillCAM_rw`, which
  supports read-back via `CAMSearch`'s own `readCam`/`camRData`). Read-back
  isn't generically possible here: `BinarySearch` has no read-back mechanism
  at all, and `XSChannelData`'s read ports are already driven internally by
  `XSNuclideLookup`'s own FSM, not free for external arbitrary-address reads.
- A completed particle's result is `n_xs` words (a `Vec`), not one word, so
  each `dut.io.out` firing gets drained into `outQ` one word per cycle
  (`drainingReg`/`drainIdxReg`) rather than enqueued in a single cycle (a
  `Queue` only accepts one enqueue per cycle).
- **A latent bug avoided, not introduced**: the original write-path pattern
  (copied from `XSAXI.scala`) sets `brespReg := SLVERR.U` directly inside the
  final `.otherwise` branch for unmapped addresses, but an unconditional
  `brespReg := bresp` right after it silently overrides that back to `OKAY`
  (the local `bresp` wire was never updated in that branch) -- so unmapped
  writes report success in both modules. Fixed here by setting `bresp :=
  SLVERR.U` instead (the wire that's actually read afterward); left alone in
  `XSAXI.scala` itself since that's untouched, already-tested code.

### `XSPipeline.scala`
Multi-nuclide XS lookup pipeline -- extends `XSNuclideLookup`'s FSM with an
outer sequential nuclide loop, now implemented (the "planned" note on
`XSNuclideLookup.scala` above is resolved).

- `XSPipeline(n_nuclides=6, n_gridpoints=225, n_xs=5, expW=8, sigW=23,
  useCAM=true)` -- `n_nuclides` resident (search engine, `XSChannelData`)
  pairs, built via a shared factory function so both `useCAM` settings
  instantiate identically (same pattern as `XSNuclideLookup`'s dispatch,
  generalized to `n_nuclides` instances via a `Seq` + `Vec`-indexed mux
  rather than a single pair of wires).
- One `Interpolation` and one `XSChannelMAC` instance, shared/time-
  multiplexed across all nuclides -- only the search engine and
  `XSChannelData` scale with `n_nuclides`, per the design decision.
- `density` is now a loadable `n_nuclides`-wide register file
  (`we_density`/`addr_density`/`data_density`), unlike `XSNuclideLookup`'s
  single externally-held wire.
- Same 5-state FSM as `XSNuclideLookup`, plus one addition: after a
  nuclide's `sChannelLoop` finishes, if it wasn't the last nuclide, `nReg`
  increments and the FSM loops back to `sSearch` instead of going to
  `sOutput`. Each nuclide's contribution chains into the next via
  `XSChannelMAC`'s `accIn`/`accOut` (`resultReg`, reset to zero only when a
  *new particle* is accepted in `sIdle`) -- exactly what that module's
  stateless-ALU design was built for.
- See the precision note under `Interpolation.scala` above for the one real
  finding from building this (not a bug in the new nuclide-loop/chaining
  logic -- confirmed by it being identical between `useCAM=true`/`false`).

### `XSKernelAXI.scala`
AXI-Lite wrapper around `XSPipeline` -- the multi-nuclide equivalent of
`XSNuclideLookupAXI`, now implemented (resolving the "not started" note on
`XSNuclideLookupAXI.scala` above). Same register-map shape (const/git-hash
id regs, soft reset, `inQ`/`outQ` push/pop + start-feed, `Vec(n_xs)` result
drained into `outQ` one word per cycle) and the same write-only load regions
for the same reasons (`BinarySearch` has no read-back; `XSPipeline` doesn't
expose one on its density register file either).

- `fillDensity_w`/`fillGrid_w`/`fillXsData_w` are now addressed as a single
  *flattened* offset spanning all `n_nuclides`, decoded here into
  `(nuclide, gridpoint[, channel])` via division/modulo by the relevant
  per-nuclide stride -- load-time-only logic, not on any per-particle
  critical path (same reasoning as `XSChannelData`'s own gridpoint/channel
  split).
- Now the project's `chiseltop` (`.gwconfig`) and `gwtests/xs.mk`'s
  `HWMODULENAME`, replacing `XSNuclideLookupAXI` there (which lives on as a
  Scala-level test, same pattern as `XSAXI` before it) -- `gwtests/tb_xs.py`
  rewritten accordingly, loading all `n_nuclides` nuclides' grid/XS-data/
  density over MMIO. Verified through cocotb/Verilator simulation
  (`make -f Makefile.gw xs`); `testhw` (real FPGA hardware) not run for it
  yet.

### `XSNuclideLookupPipelined.scala`
Fully-pipelined, 1-input/cycle single-nuclide lookup stage -- the
throughput-first counterpart to `XSNuclideLookup`'s sequential FSM
(~13 cycles/particle). Pure feed-forward datapath, no FSM, no stalls:
accepts a new particle energy every cycle and emits a new `macro_xs`
contribution every cycle, `totalLatency` (1 + interpolation's 3 + MAC's 5 =
9) cycles later. Computes all `n_xs` reaction channels in parallel via
`n_xs` instances of `XSChannelMAC` (replacing `XSNuclideLookup`'s single
shared/streamed MAC, which would otherwise cap throughput at 1 particle per
`n_xs` cycles).

Requires `CAMSearch` specifically, not `BinarySearch`: this only works
because `CAMSearch` is purely combinational (a new key produces a valid
result the same cycle, unconditionally). `BinarySearch` is busy/FSM-based
for the duration of a search and cannot accept a new key every cycle
without first being redesigned into a genuinely pipelined (per-stage)
search engine -- see `docs/design-space.md` Axis A, "pipelined
BinarySearch".

**Timing fix (2027-01-01)**: `CAMSearch`'s output (`pos`/`data`/`dataHigh`)
used to feed `Interpolation` combinationally, same cycle, with no register
in between. A real Vivado `timing_summary.rpt` (copied from the remote FPGA
build host) showed this was the dominant cause of `clkout1_primitive`
TIMING NOT MET on `XSKernelSystolicAXI`: every worst violated path was a
variant of `CAMSearch`'s 225-entry comparator/priority-encoder tree landing
directly in `Interpolation`'s first pipeline register in one 10ns cycle
(37-41 logic levels, 13.474ns data path delay). Fixed by registering
`CAMSearch`'s output (`searchRegLatency = 1` cycle) before it's consumed by
`Interpolation`/`XSChannelData`, and delaying the energy pass-through by the
same cycle to stay aligned -- `totalLatency` went from 8 to 9 as a result
(throughput unchanged, still 1/cycle). Confirmed on real FPGA hardware:
`clkout1_primitive` now closes with margin (`+0.740 ns`, `~108.0 MHz`). See
`docs/results.md` for the full before/after numbers.

`io.accIn`/`io.out.bits` follow a "presented at T=0, delayed internally to
meet `f`" convention (same as `density`), so a caller can feed the previous
stage's output straight into the next stage's `accIn` with no extra delay
of its own -- see `XSPipelineSystolic` below.

### `XSPipelineSystolic.scala`
Fully-pipelined, 1-input/cycle *multi*-nuclide XS lookup pipeline: a
systolic chain of `n_nuclides` `XSNuclideLookupPipelined` stages, the
throughput-first counterpart to `XSPipeline`'s sequential FSM
(~13*n_nuclides cycles/particle). No FIFOs needed between stages -- every
stage has the same fixed latency and nothing stalls, so a downstream
stage's `io.in.valid` is wired directly from the upstream stage's
`io.out.valid`; only the pass-through energy (delayed by `totalLatency` per
hop) needs its own register chain -- the running accumulator (`accIn`/
`accOut`) needs no extra delay, since each stage already delays it
internally (see above). Total latency is `n_nuclides * totalLatency`
cycles; throughput is still exactly 1 lookup/cycle for the whole material.
Only the search engine and `XSChannelData` are replicated per nuclide --
same "what scales with `n_nuclides`" split as `XSPipeline`, just realized
as independent pipeline stages rather than one time-shared datapath looped
by an FSM.

### `XSKernelSystolicAXI.scala`
AXI-Lite wrapper around `XSPipelineSystolic` -- same register-map shape as
`XSKernelAXI` (the flattened-offset `fillDensity_w`/`fillGrid_w`/
`fillXsData_w` decode is identical), now the project's `chiseltop`/
`HWMODULENAME`, replacing `XSKernelAXI` there. No `useCAM` flag: this
architecture requires `CAMSearch` (see `XSNuclideLookupPipelined` above).

- `resultQ` -- a FIFO of pending `Vec(n_xs)` result vectors sitting between
  `dut.io.out` and the word-at-a-time `outQ` drain. `XSPipelineSystolic` has
  no backpressure (`io.out.valid` is a fixed-latency pulse independent of
  `io.out.ready`), so without this, a result completing while a previous
  one was still draining would be silently dropped -- safe only for one
  particle in flight at a time. `resultQ` makes burst feeding (many
  particles pushed back-to-back via `pushInQ_w`, then one `startFeed_w`, no
  polling in between) safe, up to `q_len` particles buffered.
- `elapsedCycles_r` -- a hardware-only elapsed-cycle measurement, re-armed
  on every `startFeed_w` write and driven entirely by `dut.io.in`/
  `dut.io.out`'s own valid/ready signals (freezes once every particle fed
  since the arm has both been accepted and completed). Replaced an earlier,
  wrong design (a free-running counter read before/after over AXI-Lite):
  on real FPGA hardware that measured ~240x the cocotb/Verilator number for
  the same test, because every AXI-Lite register access is a real host/PCIe
  round trip on hardware but free in simulation -- it was measuring
  host/driver latency, not the DUT. `elapsedCycles_r` is immune to that,
  since host polling after the arm/freeze window is invisible to it.
- `q_len` (shared depth for `inQ`/`outQ`/`resultQ`) bounds max burst size at
  `q_len / n_xs` particles under the current "push all, poll until every
  word is ready, then drain all" host pattern -- `outQ` is the binding
  constraint, not `inQ`/`resultQ`. Briefly bumped 256 -> 4096 to test larger
  bursts; broke the real-hardware build (`.xsa`/hardware-handoff generation
  failure, mechanism not understood) for no measurable resource/timing
  benefit, so reverted back to 256. Even a working larger buffer would only
  raise the burst-size ceiling, not provide genuinely indefinite throughput
  -- see "Next steps" below.

### `common/GenVerilog.scala`
Thin wrapper around `circt.stage.ChiselStage.emitSystemVerilogFile`. The
kernel modules' `object X extends App { GenVerilog.generate(new X(...)) }`
drivers, when run, write SystemVerilog to `generated/<ModuleName>.sv` with
`--disable-all-randomization --strip-debug-info
--lowering-options=disallowLocalVariables,disallowPackedArrays`.

## Tests (`src/test/scala/xs/`)

- `BinarySearchSpec` -- loads a 225-entry odd-number table, runs both the Int
  (`BinarySearch`) and FP (`BinarySearchFP`) variants against a Scala
  reference `BinarySearchRef.search` (generic over `Ordering`), checking
  below-range, above-range, near-middle, and exact min/max keys. Passing.
- `CAMSearchSpec` -- same reference; exercises `CAMSearch` and `CAMSearchFP`,
  including a write-then-read-back check of the CAM contents via
  `writeCam`/`readCam`, at table-boundary and interior keys. Passing.
- `FPComparatorSpec` / `FPComparatorSimSpec` -- randomized cross-checks of the
  FP comparators against Scala float comparisons.
- `InterpolationSpec` -- feeds fixed + randomized `(h, e, l)` triples through
  both `Interpolation` (checked against a 3-cycle-latency Scala float
  reference `(h-e)/(h-l)`) and `InterpolationWithHardFloat` (currently only
  drives one fixed input through and prints, doesn't assert equality).
- `SRAMtestSpec` -- basic read/write sanity check for `SRAMtest`.
- `XSChannelDataSpec` -- loads every `(gridpoint, channel)` word with a
  distinct value, then reads back full rows at several gridpoints (including
  a boundary case) checking both the `row` and `row+1` reads against a Scala
  reference table. Passing; no search/interpolation/MAC wired in yet -- purely
  verifies the memory and write/read addressing in isolation.
- `XSChannelMACSpec` -- two tests, both with hand-fed inputs (no search or
  `Interpolation` wired in yet): fixed + random values streamed back-to-back
  one per cycle (exercises the 1-input/cycle throughput claim, not just a
  single shot), checked bit-exact against a Scala float reference; and a
  chained-accumulation test mirroring how `XSPipeline` will use this module --
  one channel's running total fed back in as `accIn` for the next nuclide's
  contribution, `accIn=0` to start, compared against sequential Scala
  accumulation. Passing.
- `XSNuclideLookupSpec` -- one reference function in Scala, run against the
  pipeline with `useCAM=true` *and* `useCAM=false` (same test logic, same
  energy grid/XS data/density, both search engines), across 8 particle
  energies (both out-of-range sides, exact endpoints, several interior
  points). Passing for both -- this is the test that caught the `BinarySearch`
  race condition described under `XSNuclideLookup.scala` above (`useCAM=true`
  passed before the fix; `useCAM=false` didn't).
- `XSNuclideLookupAXISpec` -- same reference/energies as `XSNuclideLookupSpec`,
  driven entirely through AXI-Lite (`Axi4Lite32BFM`) instead of poking
  `XSNuclideLookup`'s raw ports directly, for both `useCAM` settings. Passing
  -- this is the test that caught the polling bug described under "Known
  state" below (`inQCnt_r==0` isn't the same as "the result is ready").
- `XSPipelineSpec` -- all 4 combinations of `n_nuclides in {2, 6}` x
  `useCAM in {true, false}`, with deliberately distinct (non-overlapping)
  grid/XS-data/density per nuclide so a misrouted nuclide index would show
  up as a wrong answer rather than a coincidence. Compares with a 4-ULP
  tolerance (`ulpClose`), not exact equality -- see the precision note under
  `Interpolation.scala` above for why. This is the test that caught it:
  `n_nuclides=2` matched bit-exactly on the first try, `n_nuclides=6` didn't
  (until the tolerance was added), identically for both `useCAM` settings.
- `XSKernelAXISpec` -- same reference/energies/tolerance as `XSPipelineSpec`,
  driven entirely through AXI-Lite instead of `XSPipeline`'s raw ports, same
  4 combinations of `n_nuclides`/`useCAM`. Passing.
- `FPBigIntUtil.scala` -- `Float2BigInt`/`BigInt2Float`/`UnpackFloat`/`PackFloat`
  helpers used throughout the specs to poke/peek packed FP32 bit patterns.
- `RialUtil.scala` -- small helper used by `InterpolationSpec` for the rial
  variant (`fp2bigint`/`bigint2fp`).

Run with `sbt test` (per `README.md`); CI (`.github/workflows/test.yml`) does
the same on Ubuntu with Verilator.

## Known state of the kernel modules

- `BinarySearch`/`BinarySearchFP`, `CAMSearch`/`CAMSearchFP`, and both
  `Interpolation` variants are implemented and exercised by passing tests
  (module-level, not yet composed into an end-to-end pipeline).
- `CAMSearchFPNoSign` still uses the older single-`updateCam` write-only
  interface (not yet updated to the `writeCam`/`readCam` split used by
  `CAMSearch`/`CAMSearchFP`).
- `InterpolationWithCFG` is an unimplemented stub.
- `InterpolationWithHardFloat`'s test only drives one input through and
  prints the result; it doesn't assert correctness the way the rial-based
  `Interpolation` test does.
- `XSAXI.scala` wraps `CAMSearch` alone (search only, no interpolation/
  accumulation) behind a GarageWorks AXI-Lite register map, exercised via
  `src/test/scala/xs/XSAXISpec.scala`. It was the project's `chiseltop`/
  gwscript top through 2026-12-15, confirmed working end-to-end through
  `gwscript`'s `testhw` stage on real FPGA hardware (AMD Alveo V80 w/ AVED) --
  that required adding `gwtests/xs.py` (a minimal `TargetBridge(COCOTB_Bridge)`
  subclass that didn't exist yet; `Makefile.gw`'s `fpga_tb_%.py: tb_%.py
  $(BRIDGEBN).py` rule needs it to run `conv_cocotb_to_fpga`, and its absence
  made `make`'s pattern-rule resolution silently drop the rule and report the
  misleading `no rule to make target 'hw_xs'` instead of naming the missing
  file). `.gwconfig`/`gwtests/xs.mk` have since been retargeted to
  `XSNuclideLookupAXI` (see below) -- `XSAXI`/`XSAXISpec` still exist and still
  pass as a Scala-level test, same as how the individual search/interpolation
  modules already live on once superseded by composition, but it's no longer
  what `gwscript`/`testhw` exercises.
- `XSNuclideLookupAXI.scala` (see "Kernel hardware modules" above) is now the
  `chiseltop`/`HWMODULENAME`, exercised via `src/test/scala/xs/
  XSNuclideLookupAXISpec.scala` and `gwtests/tb_xs.py` (rewritten for this
  module). Confirmed passing through cocotb/Verilator simulation
  (`make -f Makefile.gw xs`, default `useCAM=true` config) as of 2026-12-19,
  and through `gwscript`'s `testhw` stage on real FPGA hardware (AMD Alveo
  V80 w/ AVED) as of 2026-12-20 -- bit-exact against the Python reference on
  every (energy, channel) pair tested (`testhw` itself took 0.3s of a 1.6s
  total `gwscript` run, i.e. just exercising an already-built/programmed
  board). Two bugs found getting the cocotb test working, beyond the AXI
  wrapper one noted above: (1) the test originally polled `inQCnt_r==0` to
  decide when a result was ready -- that only means the energy was *accepted*
  into the pipeline, not that the multi-cycle search+interpolate+MAC path has
  *finished*; needed to poll `outQCnt_r` instead (harmless for `XSAXI`/
  `CAMSearch`, whose near-zero latency hides the distinction). (2) the Python
  reference math needed every intermediate value forced to `numpy.float32`
  explicitly, not just the inputs -- Python's native `float` is always double
  precision, so computing in double and rounding once at the end gives a
  close-but-not-bit-exact answer against real FP32 hardware (the risk the
  "Next steps" section below had already flagged in advance, before anyone
  had actually hit it).

  FPGA resource usage and timing for this build (default `useCAM=true`
  config; the `useCAM=false` comparison run is still pending):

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

  Timing
  -----------------------------------------------------------------------------------------------
  Path group (clock)                        Period ns   Freq MHz     WNS ns     WHS ns  ~Fmax MHz
  -----------------------------------------------------------------------------------------------
  clk_pl_0                                     10.000     100.00      5.763      0.028      236.0
  clk_pl_2                                      4.000     250.00      0.129      0.028      258.3
  clkout1_primitive                            10.000     100.00      0.391      0.036      104.1
  -----------------------------------------------------------------------------------------------
  ```

  Tiny footprint against the V80's fabric (as expected for a single-nuclide
  instance), and timing closes on all three clock domains -- comfortably on
  `clk_pl_0`/`clkout1_primitive`, but only barely on `clk_pl_2` (+0.129 ns
  WNS against a 250 MHz target, ~258.3 MHz estimated Fmax) -- worth watching
  once a `BinarySearch` comparison run exists (its FSM/comparator path may
  behave differently) and once `XSPipeline` replicates the search engine
  `n_nuclides` times (only the search engine + `XSChannelData` are
  replicated per nuclide in the planned design -- `Interpolation` and
  `XSChannelMAC` are shared/time-multiplexed, so they don't contribute to
  this scaling).
- `src/test/scala/xs/minixs.scala` is a pure-Scala reference model of the
  *complete* kernel (search + interpolate + per-channel accumulate across
  nuclides, with a known-good checksum), used today only as a standalone
  benchmark -- it becomes the golden reference for the planned end-to-end
  (multi-nuclide) pipeline. See "Planned: complete XS lookup pipeline" below.

## Planned: complete XS lookup pipeline (Algorithm 1)

`cs2xsbench.pdf` (Tramm, Allen, Yoshii, Siegel, Wilson -- "Efficient Algorithms
for Monte Carlo Particle Transport on AI Accelerator Hardware",
https://www.sciencedirect.com/science/article/pii/S0167819125000444) describes
the XS lookup kernel in two parts:

1. **Algorithm 1 / Listing 1 (Section 2)** -- the actual per-particle compute
   kernel: for a particle at energy `e`, for every nuclide `n` in the
   material, binary-search `n`'s energy grid for the bounding gridpoints,
   compute an interpolation factor `f`, then for every reaction channel `r`
   interpolate `n`'s cross section and accumulate `density[n] * xs_interp`
   into a running macroscopic cross section vector `Sigma[r]`. This is the
   "complete computation pipeline" referred to here, and the gap called out
   above: today's modules implement its pieces, not the whole thing.
2. **Sections 3-5** -- a Cerebras WSE-2-specific scheme for decomposing that
   data/computation across the WSE-2's ~750,000-PE 2D grid (energy-band
   sorting, round-robin nuclide accumulation, diffusion-based load balancing,
   tiling). This is particular to the WSE-2's distributed-memory wafer-scale
   architecture and has no analogue in a single FPGA/ASIC accelerator core --
   **out of scope** for this repo.

### Design decisions

- `CAMSearch` is the per-nuclide energy-grid search engine for the actual
  pipeline (single-cycle lookup; the per-nuclide tables are small enough --
  default 225 entries -- that CAM's one-comparator-per-entry cost is
  acceptable). `BinarySearch` is kept and maintained in parallel purely as
  the comparison point for the repo's "energy-grid lookup: binary search vs.
  CAM-style parallel search" resource-usage study -- it is not the pipeline's
  search engine. A `useCAM: Boolean = true` constructor parameter (resolved
  at Chisel elaboration time, i.e. a Scala `if`/`else` picking which concrete
  module gets instantiated -- not a runtime mux between two always-present
  engines, so the unused one costs zero area) selects between the two, so
  the comparison can be run with the exact same pipeline wrapped around
  either engine rather than maintaining two separate pipeline
  implementations. A more general `searchEngineGen: () => Module`-style
  factory was considered and rejected: it only pays for itself across three
  or more interchangeable variants, and the actual plan here is a fixed
  two-way comparison (if CAM's resource usage doesn't hold up, the fallback
  is a different method entirely, which likely wouldn't fit this same
  result-bundle shape anyway -- not a third option on this axis).
- The rial-based `Interpolation` is used for the interpolation factor.
  Result shape is kept generic where it's cheap to do so (see `dataHigh`
  below), so swapping in `InterpolationWithHardFloat` later is a small
  change, not a rewrite.
- Linear interpolation only for now. The paper's division-free "stochastic
  interpolation" (sample a point uniformly between the two bounding
  gridpoints via a PRNG, pick whichever side of the sample the particle's
  energy falls on) was the single biggest speedup they found (65%) and is
  attractive for FPGA/ASIC since it avoids floating-point division in
  hardware entirely -- deliberately deferred to a follow-on phase, after the
  linear-interpolation pipeline is verified end-to-end.
- Default sizing reuses `minixs`'s existing parameters (`n_nuclides=6`,
  `n_gridpoints_per_nuclide=225`, `NXS=5` reaction channels) as Chisel
  constructor parameters, so the design can scale up later (e.g. toward the
  paper's 250 nuclides / 10,000 gridpoints) without a redesign.
- Sequential per particle: one particle fully completes (looping internally
  over nuclides, then reaction channels, reusing one search+interpolate+MAC
  datapath) before the next starts -- matches Algorithm 1's literal loop
  structure and keeps the first control FSM simple to build and verify.
  Parallelizing across nuclides/channels is left for a later optimization
  phase.

### Design sketch

- **`BSRes`/`CAMRes`** (`BinarySearch.scala`/`CAMSearch.scala`) gain a
  `dataHigh: UInt` field (the table entry immediately above `pos`, i.e.
  `table(pos+1)`), populated by one extra read -- always in-bounds since both
  search engines already guarantee `pos <= n_entries-2` at completion. Small,
  additive, non-breaking change (existing specs/call sites keep working
  unchanged); gives a de facto common "lookup engine" result shape
  (`found`/`pos`/`data`/`dataHigh`) shared by both existing search engines
  without introducing an unused trait/interface layer.
- **`XSPipeline`** and **`XSKernelAXI`** -- both now implemented exactly as
  sketched here; see their entries under "Kernel hardware modules" above for
  the actual details rather than duplicating them here.
- **`minixs.scala`** gets a small additive refactor: extract a pure
  `lookupOneParticle(...)` function so the existing benchmark and the new
  RTL-comparison tests share one reference implementation of Algorithm 1
  instead of re-deriving it twice.
- New tests: extend `BinarySearchSpec`/`CAMSearchSpec` for `dataHigh`; new
  `XSPipelineSpec`/`XSKernelAXISpec` checking bit-exact agreement against
  `minixs.lookupOneParticle`.

### Bridging the existing search + reciprocal-estimate modules into the pipeline

`BinarySearch` (the search engine) and the rial-based `Interpolation` (the
reciprocal-estimate `f = (h-e)/(h-l)`) are both already built and tested in
isolation. Walking the reference algorithm end to end to see exactly what
sits between them and a working pipeline surfaces the same gaps as above, a
bit more concretely:

- `BinarySearch` only ever returns `table(pos)`; `Interpolation` additionally
  needs `table(pos+1)` (`e_higher`). This is the `dataHigh` gap above --
  either extend `BinarySearch`'s result bundle with one extra, always
  in-bounds memory read (recommended; keeps a single table), or leave
  `BinarySearch` unmodified and have the pipeline hold a second, independent
  copy of each energy grid to read at `pos`/`pos+1` directly (no changes to
  `BinarySearch`, but duplicates every grid).
- Neither existing module ever touches the per-reaction-channel XS data
  (`[nuclide][gridpoint][channel]`) -- that memory, and the addressing from
  `pos`/`pos+1` into it, doesn't exist in RTL yet.
- The MAC step itself -- `xs_interp = xs_higher - f*(xs_higher-xs_lower)`,
  then `density[n]*xs_interp` accumulated into a running `macro_xs[r]` -- is
  new arithmetic with no existing module to reuse; `Interpolation` stops at
  producing `f`. Plan is to build this from the same `AddFPGeneric`/
  `MultFPGeneric` primitives `Interpolation.scala` already depends on, for
  consistency (`XSChannelMAC` above).
- How many nuclides are resident at once: one `BinarySearch`/XS-data-memory
  pair per nuclide (no reload between nuclides, modest area since each table
  is small) vs. a single shared search engine with the table reswapped per
  nuclide (less area, but a reload cost per nuclide per particle). Current
  direction is "one pair per nuclide, all resident" -- avoiding reload
  overhead from the start, given how expensive the WSE-2 paper found
  reloads/data movement to be at scale -- but still open for discussion.
- Sequencing across particles: the reference algorithm's only parallelism is
  across particles (nuclides/channels are strictly sequential within one
  particle). The current plan keeps that shape for the first RTL version --
  one datapath, time-multiplexed over nuclides and channels, one particle
  fully drained before the next starts -- with particle-level parallelism
  (multiple engines, or pipelining particles through a shared datapath) left
  as a later option rather than a day-one requirement.

### Progress so far (building the design sketch above incrementally)

- Done: `dataHigh` added to `BSRes` (`BinarySearch`/`BinarySearchFP`) and to
  `CAMRes` (`CAMSearch`/`CAMSearchFP`/`CAMSearchFPNoSign`), each with
  extended specs asserting it against the reference table. `found` also
  added to `CAMRes` (hardwired `true`), making it structurally match `BSRes`.
- Done: `XSChannelData` (see "Kernel hardware modules" above), tested
  standalone -- memory/addressing only, not yet wired to any search engine.
- Done: `XSChannelMAC` (see "Kernel hardware modules" above), tested
  standalone with hand-fed inputs -- not yet wired to `Interpolation` or
  `XSChannelData`.
- Done: `XSNuclideLookup` (see "Kernel hardware modules" above) -- the
  single-nuclide mini-pipeline, wiring all of the above together for the
  first time, verified against both `useCAM=true` and `useCAM=false`. Found
  and fixed a real race condition along the way (see its module notes).
- Done: `XSNuclideLookupAXI` (see "Kernel hardware modules" above) -- AXI-Lite
  wrapper around `XSNuclideLookup`, now the project's `chiseltop`/gwscript
  top (replacing `XSAXI`). Verified at the Scala/ChiselSim level
  (`XSNuclideLookupAXISpec`), through real cocotb/Verilator simulation
  (`gwtests/tb_xs.py`, `make -f Makefile.gw xs`), and through `testhw` on
  real FPGA hardware (AMD Alveo V80 w/ AVED) -- see "Known state" above and
  `docs/results.md` for the bugs found and the resource/timing numbers.
- Done: `XSPipeline` (see "Kernel hardware modules" above) -- extends
  `XSNuclideLookup` to `n_nuclides`, chained via `XSChannelMAC`'s
  `accIn`/`accOut`. Verified at the Scala/ChiselSim level
  (`XSPipelineSpec`, `n_nuclides in {2, 6}` x `useCAM in {true, false}`) --
  surfaced the `Interpolation` reciprocal-estimate precision note above.
- Done: `XSKernelAXI` (see "Kernel hardware modules" above) -- AXI-Lite
  wrapper around `XSPipeline`, now the project's `chiseltop`/gwscript top
  (replacing `XSNuclideLookupAXI`). Verified at the Scala/ChiselSim level
  (`XSKernelAXISpec`) and through real cocotb/Verilator simulation
  (`gwtests/tb_xs.py`, `make -f Makefile.gw xs`). `testhw` (real FPGA
  hardware) -- the actual PPA/feasibility goal -- not run for it yet.
- Not started: the `minixs` reference-function refactor and the
  still-pending `useCAM=false` (`BinarySearch`) resource/timing comparison
  (deferred, see `docs/results.md`'s "Open comparisons" -- doesn't apply to
  the systolic design below at all, which requires `CAMSearch`).
- Building incrementally, one small/independently-testable piece at a time
  rather than all at once, each verified with `mill test`/`sbt test` before
  moving to the next.
- Done: `XSNuclideLookupPipelined` (see "Kernel hardware modules" above) --
  fully-pipelined single-nuclide stage, true 1-input/cycle throughput.
  Verified via `XSNuclideLookupPipelinedSpec` (40 particles streamed
  back-to-back, zero gaps, bit-exact).
- Done: `XSPipelineSystolic` (see "Kernel hardware modules" above) -- chains
  `n_nuclides` `XSNuclideLookupPipelined` stages, no FIFOs needed between
  them. Verified via `XSPipelineSystolicSpec` (same back-to-back streaming
  test, `n_nuclides=6`, 4-ULP tolerance per the precision note above).
- Done: `XSKernelSystolicAXI` (see "Kernel hardware modules" above) --
  AXI-Lite wrapper, now the project's `chiseltop`/gwscript top (replacing
  `XSKernelAXI`, which lives on as a Scala-level test). Verified at the
  Scala/ChiselSim level, through cocotb/Verilator simulation, and through
  `testhw` on real FPGA hardware (functional correctness confirmed).
- Done: `resultQ` and `elapsedCycles_r` (see `XSKernelSystolicAXI.scala`
  above) -- burst feeding (many particles back-to-back, not one at a time)
  and a hardware-only throughput measurement. Verified in Scala/ChiselSim,
  cocotb/Verilator, and (2027-01-01) real FPGA hardware, all three reporting
  identical cycle counts. `q_len=4096` was tried and reverted (see
  `docs/results.md`).
- Done: `clkout1_primitive` timing fix (see `XSNuclideLookupPipelined.scala`
  above) -- was the top priority, now resolved and confirmed on real FPGA
  hardware (`+0.740 ns`, `~108.0 MHz`, all timing constraints met). Root
  cause identified from a real Vivado `timing_summary.rpt`, not guessed: see
  "Next steps" below and `docs/results.md` for the full story.
- Not started: a way to sustain genuinely continuous (not just
  burst-sized) particle feeding -- see "Next steps" below, now the sole
  remaining priority.

### Next steps (phased)

1. **RTL + Scala/ChiselSim verification**, **2. GarageWorks/cocotb wiring**,
   and **3. FPGA bring-up** (AMD Alveo V80 w/ AVED) -- all **done**, now at
   the fully-pipelined systolic scale (`XSKernelSystolicAXI`), not just the
   sequential one originally sketched here. See "Progress so far" above and
   `docs/results.md` for the details, resource usage, and timing numbers.
4. **Fix `clkout1_primitive` timing closure -- done (2027-01-01).**
   `XSKernelSystolicAXI` was failing timing on this clock, stable and
   reproducible across three independent FPGA builds (~76 MHz against a
   100 MHz target, unaffected by `q_len` or the `resultQ`/`elapsedCycles_r`
   additions). Root cause, confirmed directly from a copied
   `timing_summary.rpt` rather than guessed: every worst violated path was
   `CAMSearch`'s 225-entry comparator/priority-encoder tree feeding
   `Interpolation`'s first pipeline register combinationally, same cycle,
   no register in between (37-41 logic levels, 13.474ns against the 10ns
   budget). Fixed by registering `CAMSearch`'s output (and the energy
   pass-through) before it's consumed, in `XSNuclideLookupPipelined` --
   `totalLatency` went from 8 to 9 cycles/nuclide-stage (throughput
   unchanged, still 1/cycle). Confirmed on real FPGA hardware: `+0.740 ns`,
   `~108.0 MHz`.
5. **Sustain continuous (not just burst-sized) particle feeding -- now the
   sole remaining priority.** `q_len` only buffers a finite burst, and
   simply growing it is not a reliable path forward -- bumping it to 4096
   broke the real-hardware build for no measurable benefit, and even a
   working larger buffer would only raise the burst-size ceiling, not
   provide genuinely indefinite throughput. Likely direction: interleaved
   host-side draining (popping results as they appear instead of batch
   push-then-drain-all) to decouple total particles processed from buffer
   depth -- not yet designed.

Explicitly out of scope throughout: stochastic interpolation, and the WSE-2
multi-PE communication/load-balancing/tiling algorithms. (Parallelizing
across nuclides, once deferred here, is now done -- see `XSPipelineSystolic`
above; reaction channels are parallelized too, via `XSNuclideLookupPipelined`'s
`n_xs` parallel `XSChannelMAC` instances.)
