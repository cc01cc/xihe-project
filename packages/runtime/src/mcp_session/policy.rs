//! MCP restart policy split out of `mcp_session.rs`.

use std::time::{Duration, Instant};

use super::{BACKOFF_SECS, FAILURE_COOLDOWN, RESTART_BUDGET};

/// 纯重启策略：预算 / 退避 / 冷却（决策 #8），可单测。
#[derive(Debug, Default, Clone)]
pub struct RestartPolicy {
    attempt: u32,
    failed_since: Option<Instant>,
}

#[derive(Debug, PartialEq)]
pub enum PolicyOutcome {
    RetryIn(Duration),
    /// 预算耗尽：进入 Failed，冷却 5 分钟（半开）。
    Exhausted,
}

impl RestartPolicy {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn attempt(&self) -> u32 {
        self.attempt
    }

    pub fn on_success(&mut self) {
        self.attempt = 0;
        self.failed_since = None;
    }

    pub fn on_failure(&mut self) -> PolicyOutcome {
        self.attempt = self.attempt.saturating_add(1);
        if self.attempt > RESTART_BUDGET {
            self.failed_since = Some(Instant::now());
            PolicyOutcome::Exhausted
        } else {
            let index = (self.attempt as usize - 1).min(BACKOFF_SECS.len() - 1);
            PolicyOutcome::RetryIn(Duration::from_secs(BACKOFF_SECS[index]))
        }
    }

    /// 冷却结束后的下一次触发开启新一轮预算（半开）。
    pub fn cooldown_elapsed(&self) -> bool {
        self.failed_since
            .map(|since| since.elapsed() >= FAILURE_COOLDOWN)
            .unwrap_or(true)
    }

    pub fn reset_for_half_open(&mut self) {
        self.attempt = 0;
        self.failed_since = None;
    }
}
