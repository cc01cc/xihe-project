//! MCP line framing helper split out of `mcp_session.rs`.

/// 从缓冲中切出完整行（含边界处理）；调用方负责上限判定。
pub fn split_complete_lines(buf: &mut Vec<u8>) -> Vec<Vec<u8>> {
    let mut lines = Vec::new();
    while let Some(pos) = buf.iter().position(|b| *b == b'\n') {
        let mut line: Vec<u8> = buf.drain(..=pos).collect();
        line.pop(); // 去掉 '\n'
        lines.push(line);
    }
    lines
}
