const LOGIN_NEXT_KEY = "cast-login-next";

// 控制字符、Unicode 格式字符与反斜杠会被 URL 解析器忽略或改写路径结构（与 utils/url.go LocalPath 保持一致）
const UNSAFE_PATH_CHARS = /[\p{Cc}\p{Cf}\\]/u;

function sanitizeLocalPath(value: string | null | undefined): string {
  if (!value || UNSAFE_PATH_CHARS.test(value)) return "";
  const trimmed = value.trim();
  if (!trimmed.startsWith("/") || trimmed.startsWith("//")) {
    return "";
  }
  return trimmed;
}

export function rememberLoginNext(path: string): void {
  const safe = sanitizeLocalPath(path);
  try {
    if (safe) {
      window.sessionStorage.setItem(LOGIN_NEXT_KEY, safe);
    } else {
      window.sessionStorage.removeItem(LOGIN_NEXT_KEY);
    }
  } catch {}
}

export function clearLoginNext(): void {
  try {
    window.sessionStorage.removeItem(LOGIN_NEXT_KEY);
  } catch {}
}

export function resolveLoginNext(paramNext: string | null): string {
  const fromParam = sanitizeLocalPath(paramNext);
  if (fromParam) return fromParam;
  try {
    return sanitizeLocalPath(window.sessionStorage.getItem(LOGIN_NEXT_KEY));
  } catch {
    return "";
  }
}
