/**
 * 遥测**维度派生**与匿名会话 id（`lib/logger.ts` 的采集侧，不含日志入库与上报）。
 *
 * <p>从 `lib/logger.ts` 抽出：这里是纯读环境的派生函数，与 Logger 的批处理/入库解耦；
 * 判据（UA 家族、屏幕档位、release/service 版本白名单）原样搬家，行为不变。</p>
 */
import type {
    BrowserFamily,
    OsFamily,
    ReleaseChannel,
    ScreenBucket,
    TelemetryDimensions,
} from "./logger";

const ANON_SESSION_KEY = "xihe-anon-session-id";

function randomToken(length: number): string {
    const bytes = new Uint8Array(length);
    if (typeof crypto !== "undefined" && typeof crypto.getRandomValues === "function") {
        crypto.getRandomValues(bytes);
    } else {
        for (let i = 0; i < length; i += 1) bytes[i] = Math.floor(Math.random() * 256);
    }
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0"))
        .join("")
        .slice(0, length);
}

/**
 * Anonymous telemetry session id: random, per browser
 * session, rotated on login (auth calls `rotateAnonSessionId`) and cleared on
 * logout (`clearAnonSessionId`). Never derived from user identity or a device
 * fingerprint.
 */
function readAnonSessionId(): string | undefined {
    try {
        if (typeof sessionStorage === "undefined") return undefined;
        const existing = sessionStorage.getItem(ANON_SESSION_KEY);
        if (existing) return existing;
        const created = randomToken(32);
        sessionStorage.setItem(ANON_SESSION_KEY, created);
        return created;
    } catch {
        return undefined;
    }
}

export function rotateAnonSessionId(): void {
    try {
        if (typeof sessionStorage === "undefined") return;
        sessionStorage.setItem(ANON_SESSION_KEY, randomToken(32));
    } catch {
        /* storage unavailable: rotation is best-effort */
    }
}

export function clearAnonSessionId(): void {
    try {
        if (typeof sessionStorage === "undefined") return;
        sessionStorage.removeItem(ANON_SESSION_KEY);
    } catch {
        /* storage unavailable: clearing is best-effort */
    }
}

function deriveOsFamily(ua: string): OsFamily {
    if (/android/i.test(ua)) return "android";
    if (/iphone|ipad|ipod/i.test(ua)) return "ios";
    if (/windows/i.test(ua)) return "windows";
    if (/mac os x|macintosh/i.test(ua)) return "macos";
    if (/linux/i.test(ua)) return "linux";
    return "other";
}

function deriveBrowserFamily(ua: string): BrowserFamily {
    if (/edg\//i.test(ua)) return "edge";
    if (/firefox\//i.test(ua)) return "firefox";
    if (/chrome\//i.test(ua) || /chromium\//i.test(ua)) return "chrome";
    if (/safari\//i.test(ua)) return "safari";
    return "other";
}

function deriveLang(): string | undefined {
    if (typeof navigator === "undefined" || typeof navigator.language !== "string") {
        return undefined;
    }
    const normalized = navigator.language.replace(/_/g, "-").slice(0, 16);
    return /^[a-z]{2,3}(-[A-Za-z0-9]{2,8})*$/.test(normalized) ? normalized : undefined;
}

function deriveScreenBucket(): ScreenBucket | undefined {
    if (typeof screen === "undefined" || typeof screen.width !== "number") return undefined;
    const width = screen.width;
    if (width < 768) return "xs";
    if (width < 1024) return "sm";
    if (width < 1440) return "md";
    if (width < 1920) return "lg";
    return "xl";
}

function readReleaseChannel(): ReleaseChannel {
    const raw = import.meta.env.VITE_XIHE_RELEASE_CHANNEL;
    return raw === "stable" || raw === "beta" || raw === "dev" ? raw : "dev";
}

function readServiceVersion(): string | undefined {
    const raw = import.meta.env.VITE_XIHE_SERVICE_VERSION;
    return typeof raw === "string" && /^[A-Za-z0-9_.+-]{1,64}$/.test(raw) ? raw : undefined;
}

export function buildTelemetryDimensions(): TelemetryDimensions {
    const ua = typeof navigator !== "undefined" ? navigator.userAgent : "";
    const dimensions: TelemetryDimensions = {
        releaseChannel: readReleaseChannel(),
        osFamily: deriveOsFamily(ua),
        browserFamily: deriveBrowserFamily(ua),
    };
    const serviceVersion = readServiceVersion();
    if (serviceVersion) dimensions.serviceVersion = serviceVersion;
    const lang = deriveLang();
    if (lang) dimensions.lang = lang;
    const screenBucket = deriveScreenBucket();
    if (screenBucket) dimensions.screenBucket = screenBucket;
    const anonSessionId = readAnonSessionId();
    if (anonSessionId) dimensions.anonSessionId = anonSessionId;
    return dimensions;
}
