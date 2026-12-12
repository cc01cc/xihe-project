/// 生效值的来源（署名字段 `source`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WaitSource {
    Env,
    Cp,
    Default,
}

impl WaitSource {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Env => "env",
            Self::Cp => "cp",
            Self::Default => "default",
        }
    }
}

/// 下发值的性质（署名字段 `valueOrigin`）；per-call 压过配置值。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ValueOrigin {
    PerCall,
    Config,
}

impl ValueOrigin {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::PerCall => "per-call",
            Self::Config => "config",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "per-call" | "per_call" | "percall" => Some(Self::PerCall),
            "config" => Some(Self::Config),
            _ => None,
        }
    }
}

/// 一次工具调用的生效等待值 + 署名信息。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EffectiveWait {
    pub seconds: u64,
    pub source: WaitSource,
    pub value_origin: Option<ValueOrigin>,
    /// 被本跳压制的另一个值（署名用：谁被忽略）。
    pub overridden_seconds: Option<u64>,
}

impl EffectiveWait {
    /// 单行署名：`layer` / `effectiveSeconds` / `source` 加可选的
    /// `valueOrigin` / `overriddenSeconds`。
    pub fn signature(&self) -> String {
        let mut out = format!(
            "layer=runtime_exec effectiveSeconds={} source={}",
            self.seconds,
            self.source.as_str()
        );
        if let Some(origin) = self.value_origin {
            out.push_str(&format!(" valueOrigin={}", origin.as_str()));
        }
        if let Some(value) = self.overridden_seconds {
            out.push_str(&format!(" overriddenSeconds={value}"));
        }
        out
    }

    /// 超时发生时的署名：附 `origin=self`（Runtime 是最内层，到界即源头）。
    pub fn timeout_signature(&self) -> String {
        format!("{} origin=self", self.signature())
    }
}
