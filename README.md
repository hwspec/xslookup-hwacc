# xslookup-hwacc

A Chisel-based cross-section lookup accelerator.

This repository contains hardware building blocks (search, interpolation,
etc.) that accelerate a cross-section lookup kernel, a key computational
kernel in the Monte Carlo neutron transport algorithm (XSBench). See
[docs/implementation.md](docs/implementation.md) for the kernel background,
repo layout, and module-by-module implementation notes.

## Requirements

- A recent Linux distribution
- Verilator (tested with 5.044)
- GCC
- Java (JDK 8 or newer; LTS releases 8/11/17 recommended)
- sbt
- Python 3 with `pip`
- [GarageWorks](https://github.com/hwspec/garageworks) (`gwscript`, cocotb/AVED
  bridges), installed from its PyPI dev release:
  ```
  pip install garageworks==0.2.0.dev1792970358
  ```
  (see [PyPI](https://pypi.org/project/garageworks/#history) for the latest
  dev version)

- [optional] Vivado to compile FPGA firmware and program the board

The Chisel library (`io.github.hwspec::garageworks`, see [build.sbt](build.sbt))
is resolved from Sonatype Central's Maven snapshot repository, so no local
build of GarageWorks is needed on the Scala side either.

### Checkout

This repo pulls in `berkeley-hardfloat` and `rial-tmpfix` as git submodules:

```bash
git clone --recurse-submodules https://github.com/hwspec/xslookup-hwacc.git
```

(or run `make` / `git submodule update --init` after a plain clone)

### Verilator

If you need to build Verilator locally, the build script from GarageWorks
works well:

```bash
curl -O https://raw.githubusercontent.com/hwspec/garageworks/main/misc/build_verilator.sh
sh build_verilator.sh INSTDIR
```

NOTE: add INSTDIR/bin to PATH

## Build and run tests on Verilator

The command below prepares the environment, builds the design, and runs the
default test (`gwtests/tb_xs.py`).
```
gwscript
```

## FPGA tests

- Supported FPGA platform: AMD Alveo V80 FPGA with AVED

If you want to run FPGA tests on the V80 AVED stack, set up the environment
to build the V80 AVED stack first:

```
export XILINXD_LICENSE_FILE=...
source $INSTDIR/2025.1/Vitis/settings64.sh
export PATH="$INSTDIR/2025.1/gnu/armr5/lin/gcc-arm-none-eabi/bin:$PATH"
```

Then,
```
gwscript --fpga
```
(use `gwscript --enable-fpga` to make FPGA stages run by default, without
needing `--fpga` each time)

## gwscript options

```
gwscript --status        # stage states, incl. computed "stale (reason)"
gwscript --dry-run       # what would run and why; runs nothing
gwscript --resume [STAGE]
gwscript --clean | --clean-all
```

- A successful stage becomes **stale** when an upstream stage re-runs or its
  inputs change (sources, tests, relevant `.gwconfig` keys, AVED-gw commit);
  `--resume` re-runs stale stages.
- Ctrl-C / SIGTERM / tmux kill marks a stage **interrupted**; it is re-run on resume.
- One gwscript per project at a time (`.gwlock`); `programhw`/`testhw` also take a
  per-board lock in `/tmp`, shared across users.
- Each stage result in `.gwstage-results.json` records provenance (host, tool
  versions, git commit/dirty, config).

## gwscript as an MCP server

The same script runs as an MCP server, so Claude Code (or any MCP client) can
drive the workflow. Tools call the command line underneath, so state, locks and
logs are shared with local runs.

```
pip install mcp
claude mcp add gwscript -- gwscript -C /path/to/xslookup-hwacc --mcp
```

Tools: `status`, `dry_run`, `next_stage`, `results`, `log`, `run`, `job`, `jobs`,
`cancel`, `clean`, `sudoers`. `run` starts a background job and returns at once
(builds take a while); poll `job`/`status`/`log`. Jobs live in `.gwjobs/` and
survive server restarts. `cancel` marks the stage interrupted (and kills a tmux build).

Non-interactive runs (MCP, tmux) cannot prompt for a password, so `programhw`
needs passwordless sudo for `ami_tool` and the PCIe rescan:

```
gwscript --sudoers          # prints the line to add
sudo visudo -f /etc/sudoers.d/gwscript
```

## Running Scala-level unit tests

In addition to the GarageWorks/cocotb flow above, the kernel modules have
ChiselSim/scalatest specs under `src/test/scala/xs/`:

```bash
sbt test
```

## Repo layout

```
.gwconfig                        # chiseltop, testdir, tests for gwscript
src/main/scala/xs/                # kernel hardware modules (search, interpolation, ...)
src/main/scala/common/GenVerilog.scala  # Verilog emission helper
src/test/scala/xs/                # ChiselSim/scalatest specs
rial-tmpfix/                      # git submodule: real-number arithmetic library
berkeley-hardfloat/                # git submodule: IEEE754 recoded-format FP primitives
gwtests/
  tb_xs.py                        # cocotb testbench for the XSAXI wrapper
  xs.mk                           # repo-specific settings included by Makefile.gw
  Makefile.gw                     # make xs (sim), make hw_xs (V80), make list
docs/
  implementation.md               # kernel background and module-by-module notes
```

Related publication: https://www.sciencedirect.com/science/article/pii/S0167819125000444

Please contact Kazutomo Yoshii <kazutomo@anl.gov> if you have any question.
