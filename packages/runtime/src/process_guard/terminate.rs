use super::*;

/// 按 PID 杀掉整棵进程树（Windows `taskkill /T /F`）。
///
/// `pub(crate)`：插件 runner（`crate::plugin::runner`）拿它做崩溃回收，
/// 保证"进程树整棵杀"只有这一份实现，不在第二个地方再写一次 `taskkill` 口径。
#[cfg(windows)]
pub(crate) async fn terminate_process_tree(pid: u32) -> Result<()> {
    #[cfg(test)]
    if let Some(injected) = test_seam::take() {
        return Err(injected);
    }
    let pid_arg = pid.to_string();
    let mut command = tokio::process::Command::new("taskkill");
    command.args(["/PID", pid_arg.as_str(), "/T", "/F"]);
    hide_console_window(&mut command);
    let output = command.output().await.map_err(RuntimeError::Io)?;
    if !output.status.success()
        && !String::from_utf8_lossy(&output.stderr)
            .to_ascii_lowercase()
            .contains("not found")
    {
        return Err(RuntimeError::ProcessTreeCleanupFailed {
            detail: String::from_utf8_lossy(&output.stderr).trim().to_string(),
        });
    }
    Ok(())
}
