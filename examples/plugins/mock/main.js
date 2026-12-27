axiom.registerResponse("mock", ctx => {
    if (ctx.response.body === null) return;
    const body = axiom.settings.get("body");
    JSON.parse(body);
    ctx.response.body = body;
    ctx.response.status = Number(axiom.settings.get("status"));
    ctx.response.headers["content-type"] = "application/json; charset=utf-8";
});
