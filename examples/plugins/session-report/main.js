function report(ctx) {
    const hosts = new Map();
    for (const row of ctx.rows) {
        if (!row.method) continue;
        const host = row.host || "未知主机";
        const entry = hosts.get(host) || {count:0, errors:0, ms:0};
        entry.count++;
        entry.ms += row.duration;
        if (row.status >= 400) entry.errors++;
        hosts.set(host, entry);
    }
    const rows = Array.from(hosts, ([host, x]) =>
        [host, String(x.count), String(x.errors), Math.round(x.ms / x.count) + " ms"]);
    return rows.sort((a, b) => Number(b[1]) - Number(a[1]));
}
const header = ["主机", "请求", "错误", "平均耗时"];
axiom.registerAnalyzer("hosts", ctx => {
    const rows = report(ctx);
    return {sections:[{
        title: "HTTP · " + rows.length + " 个主机",
        rows: [header, ...rows.slice(0, 499)],
        text: rows.length > 499 ? "仅显示前 499 个主机，导出可查看完整结果。" : "错误统计 HTTP 400 及以上的响应。"
    }]};
});
axiom.registerExporter("markdown", ctx => {
    const rows = [header, header.map(() => "---"), ...report(ctx)];
    return "# HTTP 会话报告\n\n" + rows.map(row =>
        "| " + row.map(s => s.replace(/[|<>\r\n]/g, "_")).join(" | ") + " |").join("\n") + "\n";
});
