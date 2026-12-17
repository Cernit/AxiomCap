// 响应交付前。模拟列表只返回第一项。
if (response.status === 200 && response.body &&
    response.headers["content-type"]?.includes("application/json")) {
  const data = JSON.parse(response.body)
  if (Array.isArray(data.items)) {
    console.log("原有", data.items.length, "项")
    data.items = data.items.slice(0, 1)
    response.body = JSON.stringify(data)
    response.headers["x-debug"] = "local"
  }
}
