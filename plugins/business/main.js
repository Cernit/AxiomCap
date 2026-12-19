const field = axiom.settings.get("field");
const successValue = axiom.settings.get("success");
const showOK = axiom.settings.get("showOK");

function read(ctx) {
    const response = ctx.response;
    if (!response) return {reason: "这条记录没有原始响应。"};
    if (response.partial) return {reason: "原始响应不完整，无法读取业务状态码。"};
    if (response.body == null) return {reason: "原始响应正文无法读取为文本，可能是二进制数据、正文过大或解压失败。"};
    if (!response.body.trim()) return {reason: "原始响应正文为空。"};
    let data;
    try { data = JSON.parse(response.body); }
    catch { return {reason: "原始响应正文不是有效的 JSON。"}; }
    if (!data || typeof data !== "object" || Array.isArray(data))
        return {reason: "需要一个 JSON 对象才能读取顶层字段。"};
    if (!Object.hasOwn(data, field))
        return {reason: `JSON 顶层没有「${field}」字段。可在插件的「设置与范围」中修改字段名，保存后重新启用。`};
    const code = data[field];
    if (typeof code !== "number" && typeof code !== "string")
        return {reason: `「${field}」的值需要是数字或字符串。`};
    return {
        code: String(code),
        success: String(code) === successValue,
        message: String(data.message ?? data.msg ?? "")
    };
}
axiom.registerAnnotation("status", ctx => {
    const result = read(ctx);
    if (result.reason || result.success && !showOK) return null;
    return result.success ? {text:"业务成功", color:"green"} :
        {text:("业务异常 " + result.code.slice(0, 20)).trim(), color:"red"};
});
axiom.registerInspector("detail", ctx => {
    const result = read(ctx);
    if (result.reason) return {sections:[{title: "未显示业务标签", text: result.reason}]};
    return {sections:[{
        title: result.success ? "业务成功" : "业务异常",
        rows: [["HTTP", String(ctx.status)], ["顶层状态码字段", field],
               ["业务状态码", result.code], ["成功值", successValue]],
        badge: result.success && !showOK ? "已关闭「标记成功响应」" : undefined,
        text: result.message
    }]};
});
