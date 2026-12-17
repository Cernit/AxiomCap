module.exports = function parse(ctx) {
    let request, errors;
    try { request = JSON.parse(ctx.request?.body); } catch { return null; }
    if (typeof request?.query !== "string") return null;
    try { errors = JSON.parse(ctx.response?.body)?.errors; } catch {}
    const name = request.operationName || request.query.match(/(?:query|mutation|subscription)\s+(\w+)/)?.[1];
    return {
        name: typeof name === "string" ? name : "GraphQL",
        query: request.query,
        variables: request.variables,
        errors: Array.isArray(errors) && errors.length ? errors : null
    };
};
