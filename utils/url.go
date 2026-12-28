package utils

import (
	"net/http"
	"net/url"
	"strings"
	"unicode"
)

// RequestScheme 返回请求的外部协议
func RequestScheme(req *http.Request) string {
	if req == nil {
		return "http"
	}
	if proto := firstHeaderToken(req.Header.Get("X-Forwarded-Proto")); proto != "" {
		return strings.ToLower(proto)
	}
	if req.TLS != nil {
		return "https"
	}
	return "http"
}

// RequestOrigin 返回请求的外部来源
func RequestOrigin(req *http.Request) string {
	if req == nil {
		return ""
	}
	host := firstHeaderToken(req.Header.Get("X-Forwarded-Host"))
	if host == "" {
		host = req.Host
	}
	return RequestScheme(req) + "://" + host
}

// OIDCCallbackURL 构造 OIDC 回调地址
func OIDCCallbackURL(req *http.Request, basePath string) string {
	return RequestOrigin(req) + basePath + "/api/auth/oidc/callback"
}

// CookieName 在 HTTPS 下自动使用 __Host- 前缀增强安全性
func CookieName(req *http.Request, name string) string {
	if RequestScheme(req) == "https" {
		return "__Host-" + name
	}
	return name
}

// LocalPath 校验并返回安全的站内相对路径，拒绝协议相对地址、反斜杠、控制字符与 Unicode 格式字符（与 web/src/utils/login.ts 保持一致）
func LocalPath(raw string) string {
	if !strings.HasPrefix(raw, "/") || strings.HasPrefix(raw, "//") {
		return ""
	}
	for _, r := range raw {
		if r == '\\' || unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return ""
		}
	}
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "" || u.Host != "" {
		return ""
	}
	return raw
}

func firstHeaderToken(raw string) string {
	if idx := strings.Index(raw, ","); idx >= 0 {
		raw = raw[:idx]
	}
	return strings.TrimSpace(raw)
}
