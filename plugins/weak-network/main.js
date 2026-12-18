const presets = {
    "弱网": {delayMs:400, jitterMs:100, upKiB:32, downKiB:128},
    "高延迟": {delayMs:1500, jitterMs:300},
    "上传受限": {upKiB:16},
    "间歇中断": {dropPercent:30},
    "等待后断开": {dropPercent:100, stallMs:15000}
};

axiom.registerNetworkProfile("network", () => {
    const get = key => axiom.settings.get(key);
    const mode = get("mode");
    if (mode !== "自定义") return presets[mode];
    const dropPercent = get("dropPercent");
    return {
        delayMs: get("delayMs"),
        jitterMs: get("jitterMs"),
        upKiB: get("upKiB"),
        downKiB: get("downKiB"),
        dropPercent,
        stallMs: dropPercent ? get("stallMs") : 0
    };
});
