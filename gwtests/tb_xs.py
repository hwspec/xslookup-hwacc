import cocotb
from garageworks.bridge.cocotb_bridge import COCOTB_Bridge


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


@cocotb.test()
async def sim_xs(cocotb_dut):
    dut = COCOTB_Bridge(cocotb_dut)
    await dut.setup()

    await dut.expectWord(dut.p.const1_r, dut.p.const1)
    await dut.expectWord(dut.p.const2_r, dut.p.const2)
    await dut.softReset()
    await dut.expectWord(dut.p.inQCnt_r, 0)
    await dut.expectWord(dut.p.outQCnt_r, 0)

    lowval = 1000
    delta = 10
    data = [lowval + i * delta for i in range(dut.p.n_entries)]

    # fill CAM and verify the data stuck
    for i, d in enumerate(data):
        await dut.writeWord(dut.p.fillCAM_rw + i * 4, d)
    for i, d in enumerate(data):
        await dut.expectWord(dut.p.fillCAM_rw + i * 4, d)

    # push a few search keys through the pipeline and check the results
    skeys = [data[0] - 1, data[len(data) // 2] - 1, data[-2] - 1]
    for k in skeys:
        await dut.writeWord(dut.p.pushInQ_w, k)
    await dut.expectWord(dut.p.inQCnt_r, len(skeys))

    await dut.writeWord(dut.p.startFeed_w, 1)
    while await dut.readWord(dut.p.inQCnt_r) != 0:
        pass

    for k in skeys:
        pos = await dut.readWord(dut.p.popOutQ_r)
        refpos = binsearch(data, k)
        dut.log.info(f"key={k} pos={pos} refpos={refpos}")
        assert pos == refpos

    dut.log.info("Done!!\n")
