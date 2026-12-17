// 请求发送前。只改名为 page 且值为 1 的参数。
if (request.method === "GET") {
  const before = request.url
  request.url = before.replace(/([?&])page=1(?=&|$)/, "$1page=2")
  console.log(before, "→", request.url)
}
