<!-- pr: mcp-transport-cancel-p4 -->

- MCP HTTP 传输改为可取消执行：用户点「停止」后协程取消即时送达（旧实现阻塞 IO 线程钉死到 60s 读超时，取消形同虚设）；与 LLM 流式通道同款 enqueue + suspendCancellableCoroutine 纪律
- McpConnect 新增 SSRF 防护：内网 / 保留网段 / 云元数据地址（169.254.169.254 等）不再可被模型自由连接（prompt injection 探测通道关闭）；localhost/127.0.0.1 本地桥接服务器不受影响（文档明示的合法用法）
