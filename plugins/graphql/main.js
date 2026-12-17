const parse = require("lib/query.js");
axiom.registerInspector("query", ctx => {
    const op = parse(ctx);
    if (!op) return null;
    const sections = [{ title: op.name, code: op.query }];
    if (op.errors) sections.push({title: "错误", json: op.errors});
    if (op.variables && axiom.settings.get("showVariables"))
        sections.push({title: "变量", json: op.variables});
    return {sections};
});
axiom.registerAnnotation("operation", ctx => {
    const op = parse(ctx);
    if (!op) return null;
    if (op.errors && axiom.settings.get("markErrors"))
        return {text: "GraphQL 错误", color: "red"};
    return {text: op.name.slice(0, 36).trim() || "GraphQL", color: "blue"};
});
