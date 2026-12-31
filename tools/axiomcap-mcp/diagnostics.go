package main

import (
	"encoding/json"
	"errors"
	"fmt"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Present only known codes. Never relay the phone's error body or local paths.
type diagnostic struct {
	Code        string `json:"code"`
	Message     string `json:"message"`
	Suggestion  string `json:"suggestion"`
	Retryable   bool   `json:"retryable"`
	OperationID string `json:"operationId,omitempty"`
}

type recoveryError struct {
	cause error
	id    string
}

func (r *recoveryError) Error() string {
	return fmt.Sprintf("%s (operationId=%s, check operations_get before retrying)", r.cause, r.id)
}
func (r *recoveryError) Unwrap() error { return r.cause }

func describeError(err error, readOnly bool) (diagnostic, bool) {
	var d diagnostic
	if recovery, ok := errors.AsType[*recoveryError](err); ok {
		d.OperationID, err = recovery.id, recovery.cause
	}
	d.Code = err.Error()
	switch d.Code {
	case "pair_required":
		d.Message, d.Suggestion = "没有选中已配对的手机，或本机缺少配对资料", "运行 axiomcap-mcp devices 核对选择，再用 connect 连接手机。"
	case "unauthorized":
		d.Message, d.Suggestion = "手机未授权当前电脑", "核对所选手机和系统账户，运行 axiomcap-mcp connect 手机IP 重新配对。"
	case "device_identity_mismatch":
		d.Message, d.Suggestion = "手机身份不匹配", "停止操作，核对地址和已配对的手机，保留原配对。"
	case "device_unavailable":
		d.Message, d.Suggestion = "无法连接手机或未收到有效响应", "检查手机远程开关、网络和控制地址，换网后运行 axiomcap-mcp connect 新地址。"
		if failure, ok := errors.AsType[*transportFailure](err); ok {
			switch {
			case failure.reused:
				d.Message = "复用已有连接时，发送请求或等待手机响应"
			case failure.connected:
				d.Message = "连接已建立，发送请求或等待手机响应"
			case failure.handshake:
				d.Message = "与手机进行 TLS 握手"
			case failure.dial:
				d.Message = "与手机控制端口建立 TCP 连接"
			default:
				d.Message = "等待可用连接"
			}
			if failure.timeout {
				d.Message += "超时"
			} else {
				d.Message += "失败"
			}
		}
	case "version_mismatch":
		d.Message, d.Suggestion = "手机 API 与电脑程序版本不兼容", "核对手机版本与 server_info，更新后重启宿主的 MCP 服务并刷新工具。"
	case "needs_device_action":
		d.Message, d.Suggestion = "需要在手机上操作", "请在手机查看配对、系统授权或工作区提示。"
	case "pairing_expired":
		d.Message, d.Suggestion = "等待配对确认超时", "再次运行 connect，在手机倒计时内核对新配对码。"
	case "forbidden":
		d.Message, d.Suggestion = "当前操作未获许可", "检查手机授权和 capabilities 提供的操作范围。"
	case "invalid_argument", "unsupported_scope":
		d.Message, d.Suggestion = "参数或范围不受支持", "核对工具参数和手机 capabilities，升级后检查 server_info。"
	case "cursor_expired", "revision_conflict":
		d.Message, d.Suggestion = "游标失效或数据版本已改变", "丢弃旧游标和未完成的统计，重新读取当前版本。"
	case "timeout":
		d.Message, d.Suggestion = "手机处理超时", "核对当前状态。若涉及写入，先用原操作 ID 查询回执。"
	case "busy":
		d.Message, d.Suggestion = "手机正忙", "等当前任务结束后再查询。写入前先核对状态。"
		d.Retryable = readOnly
	case "history_active":
		d.Message, d.Suggestion = "会话仍在录制", "用 liveHistory 查看当前快照。"
	case "history_closing":
		d.Message, d.Suggestion = "会话正在写盘", "等待 historyStatus 变为 closed，再用 closedHistory 查询。"
	case "outcome_unknown":
		d.Message, d.Suggestion = "无法确定操作结果", "检查当前状态和原操作回执，不要重复提交。"
	case "stale_session":
		d.Message, d.Suggestion = "指定的会话已结束或已切换", "重新读取 capture_status，核对会话 ID。"
	case "confirmation_expired":
		d.Message, d.Suggestion = "本次变更确认已过期", "重新读取配置并预览变更，核对后再提交。"
	case "output_limit", "mcp_output_limit":
		d.Message, d.Suggestion = "结果超出返回上限", "缩小范围或用更小的 limit 重新查询。MCP 输出受限时可改用 CLI。"
	case "internal_error":
		d.Message, d.Suggestion = "手机处理请求时出错", "查看手机上的提示并核对当前状态。"
	case "storage_low":
		d.Message, d.Suggestion = "手机可用存储空间不足", "为暂存文件和新存档腾出空间，另留 64 MiB。确认导入已失败后，可在文件有效期内使用原 fileId 和新的 operationId 重试。"
	case "storage_failed":
		d.Message, d.Suggestion = "手机存储操作失败", "检查可用空间和保存结果。"
	case "body_export_failed":
		d.Message, d.Suggestion = "无法在电脑上保存正文", "检查电脑临时目录的写入权限和可用空间。"
	case "body_decode_failed":
		d.Message, d.Suggestion = "无法解压 gzip 正文", "检查压缩流是否完整，或省略 decompress 导出原始字节。"
	case "body_decode_limit":
		d.Message, d.Suggestion = "解压后的正文超过 64 MiB", "省略 decompress 导出原始字节。"
	case "history_damaged":
		d.Message, d.Suggestion = "会话存档损坏", "在手机核对存档状态，说明缺失内容对分析的影响。"
	case "not_found":
		d.Message, d.Suggestion = "未找到指定对象", "核对设备、会话和引用。找不到回执时先检查操作是否生效。"
	default:
		return diagnostic{}, false
	}
	if d.OperationID != "" {
		d.Suggestion = "用返回的 operationId 调用 operations_get 核对回执，不要重复提交。"
		d.Retryable = false
	}
	return d, true
}

func (d diagnostic) String() string {
	text := d.Code + " · " + d.Message + "。" + d.Suggestion
	if d.OperationID != "" {
		text += " operationId=" + d.OperationID
	}
	return text
}

func toolFailure(err error, readOnly bool) *mcp.CallToolResult {
	d, ok := describeError(err, readOnly)
	if !ok {
		d = diagnostic{Code: "desktop_error", Message: "电脑端无法完成操作", Suggestion: "运行 axiomcap-mcp devices 检查本机配对资料和设备状态。"}
	}
	raw, _ := json.Marshal(d)
	return &mcp.CallToolResult{IsError: true, StructuredContent: d, Content: []mcp.Content{&mcp.TextContent{Text: string(raw)}}}
}
