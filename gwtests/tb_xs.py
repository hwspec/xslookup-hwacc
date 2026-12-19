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


def ref_macro_xs(grid, xs_data, density, e, n_xs):
    e = f32(e)
    lower = binsearch(grid, e)
    e_lower = grid[lower]
    e_higher = grid[lower + 1]
    f = f32(f32(e_higher - e) / f32(e_higher - e_lower))
    result = []
    for ch in range(n_xs):
        xs_lower = xs_data[lower][ch]
        xs_higher = xs_data[lower + 1][ch]
        xs_interp = f32(xs_higher - f32(f * f32(xs_higher - xs_lower)))
        result.append(float(f32(density * xs_interp)))
    return result


@cocotb.test()
async def sim_xs(cocotb_dut):
    dut = COCOTB_Bridge(cocotb_dut)
    await dut.setup()

    await dut.expectWord(dut.p.const1_r, dut.p.const1)
    await dut.expectWord(dut.p.const2_r, dut.p.const2)
    await dut.softReset()
    await dut.expectWord(dut.p.inQCnt_r, 0)
    await dut.expectWord(dut.p.outQCnt_r, 0)

    n_gridpoints = dut.p.n_gridpoints
    n_xs = dut.p.n_xs
    density = f32(2.5)

    # same reference setup as XSNuclideLookupAXISpec.scala (Scala-level test)
    grid = [f32(f32(1000.0) + f32(i) * f32(10.0)) for i in range(n_gridpoints)]
    xs_data = [
        [f32(f32(1.0) + f32(g) * f32(0.01) + f32(ch) * f32(0.1)) for ch in range(n_xs)]
        for g in range(n_gridpoints)
    ]

    for i, v in enumerate(grid):
        await dut.writeWord(dut.p.fillGrid_w + i * 4, float_to_word(v))

    for g in range(n_gridpoints):
        for ch in range(n_xs):
            await dut.writeWord(dut.p.fillXsData_w + (g * n_xs + ch) * 4, float_to_word(xs_data[g][ch]))

    await dut.writeWord(dut.p.density_rw, float_to_word(density))
    await dut.expectWord(dut.p.density_rw, float_to_word(density))

    energies = [
        grid[0] - 1, grid[-1] + 1,            # out of range both sides
        grid[0], grid[-1],                    # exact endpoints
        grid[10], grid[10] + 3, grid[100] - 2, grid[n_gridpoints // 2] + 1,
    ]

    for e in energies:
        await dut.expectWord(dut.p.inQCnt_r, 0)
        await dut.writeWord(dut.p.pushInQ_w, float_to_word(e))
        await dut.writeWord(dut.p.startFeed_w, 1)

        # inQCnt_r==0 only means the energy was accepted into the pipeline,
        # not that the multi-cycle search+interpolate+MAC path has produced
        # a result yet -- wait for outQ to actually hold all n_xs words.
        while await dut.readWord(dut.p.outQCnt_r) < n_xs:
            pass

        ref = ref_macro_xs(grid, xs_data, density, e, n_xs)
        for ch in range(n_xs):
            got = word_to_float(await dut.readWord(dut.p.popOutQ_r))
            dut.log.info(f"e={e} ch={ch} got={got} ref={ref[ch]}")
            assert got == ref[ch], f"e={e} ch={ch} got={got} ref={ref[ch]}"

    dut.log.info("Done!!\n")
