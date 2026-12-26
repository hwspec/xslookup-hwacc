import struct

import cocotb
import numpy as np
from garageworks.bridge.cocotb_bridge import COCOTB_Bridge

# Every reference value/intermediate below is kept as np.float32 explicitly
# (never a bare Python float/double) so each +,-,*,/ rounds to FP32 at every
# step, the same way Scala's Float (and the hardware) does -- computing in
# Python's native double precision and rounding once at the end gives a
# different, merely-close answer, not a bit-exact one.
f32 = np.float32


def float_to_word(f):
    return struct.unpack("<I", struct.pack("<f", f))[0]


def word_to_float(w):
    return struct.unpack("<f", struct.pack("<I", w))[0]


def binsearch(data, key):
    left = 0
    right = len(data) - 1
    while (right - left) > 1:
        mid = left + (right - left) // 2
        if data[mid] > key:
            right = mid
        else:
            left = mid
    return left


def ulp_close(a, b, max_ulps=4):
    # Interpolation's reciprocal estimate is an approximation of division,
    # not exact division -- chaining accIn/accOut across several nuclides
    # surfaces ~1-2 ULP of difference against an exact-division reference
    # (see XSPipelineSpec/docs/implementation.md for the full story).
    ab = struct.unpack("<i", struct.pack("<f", a))[0]
    bb = struct.unpack("<i", struct.pack("<f", b))[0]
    return abs(ab - bb) <= max_ulps


def grid_for(n, n_gridpoints):
    return [f32(f32(1000.0) + f32(n) * f32(50000.0) + f32(i) * f32(10.0)) for i in range(n_gridpoints)]


def xs_data_for(n, n_gridpoints, n_xs):
    return [
        [f32(f32(1.0) + f32(n) * f32(10.0) + f32(g) * f32(0.01) + f32(ch) * f32(0.1)) for ch in range(n_xs)]
        for g in range(n_gridpoints)
    ]


def density_for(n):
    return f32(f32(1.0) + f32(n) * f32(0.5))


def ref_macro_xs(n_nuclides, grids, xs_datas, densities, e, n_xs):
    e = f32(e)
    result = [f32(0.0)] * n_xs
    for n in range(n_nuclides):
        grid = grids[n]
        xs_data = xs_datas[n]
        density = densities[n]
        lower = binsearch(grid, e)
        e_lower = grid[lower]
        e_higher = grid[lower + 1]
        f = f32(f32(e_higher - e) / f32(e_higher - e_lower))
        for ch in range(n_xs):
            xs_lower = xs_data[lower][ch]
            xs_higher = xs_data[lower + 1][ch]
            xs_interp = f32(xs_higher - f32(f * f32(xs_higher - xs_lower)))
            result[ch] = f32(result[ch] + f32(density * xs_interp))
    return [float(v) for v in result]


@cocotb.test()
async def sim_xs(cocotb_dut):
    dut = COCOTB_Bridge(cocotb_dut)
    await dut.setup()

    await dut.expectWord(dut.p.const1_r, dut.p.const1)
    await dut.expectWord(dut.p.const2_r, dut.p.const2)
    await dut.softReset()
    await dut.expectWord(dut.p.inQCnt_r, 0)
    await dut.expectWord(dut.p.outQCnt_r, 0)

    n_nuclides = dut.p.n_nuclides
    n_gridpoints = dut.p.n_gridpoints
    n_xs = dut.p.n_xs

    # same reference setup as XSKernelAXISpec.scala (Scala-level test)
    grids = [grid_for(n, n_gridpoints) for n in range(n_nuclides)]
    xs_datas = [xs_data_for(n, n_gridpoints, n_xs) for n in range(n_nuclides)]
    densities = [density_for(n) for n in range(n_nuclides)]

    for n in range(n_nuclides):
        for i, v in enumerate(grids[n]):
            await dut.writeWord(dut.p.fillGrid_w + (n * n_gridpoints + i) * 4, float_to_word(v))
        for g in range(n_gridpoints):
            for ch in range(n_xs):
                offset = n * n_gridpoints * n_xs + g * n_xs + ch
                await dut.writeWord(dut.p.fillXsData_w + offset * 4, float_to_word(xs_datas[n][g][ch]))
        await dut.writeWord(dut.p.fillDensity_w + n * 4, float_to_word(densities[n]))

    grid0 = grids[0]
    energies = [
        grid0[0] - 1, grid0[-1] + 1,            # out of range both sides
        grid0[0], grid0[-1],                    # exact endpoints
        grid0[10], grid0[10] + 3, grid0[100] - 2, grid0[n_gridpoints // 2] + 1,
    ]

    # cycleCount_r (currently only present on XSKernelSystolicAXI) is a
    # free-running 32-bit cycle counter, read-before/read-after so we can
    # report an actually-measured cycles/particle number from real hardware
    # -- debugprint's printf timestamps are simulation-only and don't exist
    # on real silicon, so this register is the only way to get this on FPGA.
    has_cycle_counter = hasattr(dut.p, "cycleCount_r")
    cycle_before = await dut.readWord(dut.p.cycleCount_r) if has_cycle_counter else None

    for e in energies:
        await dut.expectWord(dut.p.inQCnt_r, 0)
        await dut.writeWord(dut.p.pushInQ_w, float_to_word(e))
        await dut.writeWord(dut.p.startFeed_w, 1)

        # inQCnt_r==0 only means the energy was accepted into the pipeline,
        # not that the multi-cycle search+interpolate+MAC path (now looped
        # n_nuclides times) has produced a result yet -- wait for outQ to
        # actually hold all n_xs words.
        while await dut.readWord(dut.p.outQCnt_r) < n_xs:
            pass

        ref = ref_macro_xs(n_nuclides, grids, xs_datas, densities, e, n_xs)
        for ch in range(n_xs):
            got = word_to_float(await dut.readWord(dut.p.popOutQ_r))
            dut.log.info(f"e={e} ch={ch} got={got} ref={ref[ch]}")
            assert ulp_close(got, ref[ch]), f"e={e} ch={ch} got={got} ref={ref[ch]}"

    if has_cycle_counter:
        cycle_after = await dut.readWord(dut.p.cycleCount_r)
        # 32-bit free-running counter: handle the (here, unlikely) single
        # wraparound case rather than report a bogus negative delta.
        elapsed = (cycle_after - cycle_before) & 0xFFFFFFFF
        dut.log.info(
            f"cycleCount_r: before={cycle_before} after={cycle_after} "
            f"elapsed={elapsed} cycles for {len(energies)} particles "
            f"({elapsed / len(energies):.1f} cycles/particle, includes "
            f"AXI-Lite push/poll/pop overhead -- see XSKernelSystolicAXI's "
            f"module doc for why this register-map path is not a measurement "
            f"of the dut's own 1-input/cycle throughput)"
        )

    dut.log.info("Done!!\n")
