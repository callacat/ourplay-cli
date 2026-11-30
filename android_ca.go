//go:build !windows

package main

// Android 壳适配（二）：CGO_ENABLED=0 的 Go 在 Android 上没有 /etc/ssl/certs，
// x509 系统根池为空 → 所有 HTTPS 报 "certificate signed by unknown authority"
//（真机 PHM110 实测 2026-11-30）。Android 系统 CA 实际在
// /system/etc/security/cacerts/<hash>.0（DER 格式），这里读到后作为 fallback roots 注入。
// 只在目录存在时生效（桌面 Linux/Windows 自动跳过），不涉及协议逻辑。

import (
	"bytes"
	"crypto/x509"
	"os"
	"path/filepath"
)

func init() {
	const androidCACerts = "/system/etc/security/cacerts"
	if st, err := os.Stat(androidCACerts); err != nil || !st.IsDir() {
		return
	}
	pool, err := x509.SystemCertPool()
	if err != nil || pool == nil {
		pool = x509.NewCertPool()
	}
	files, _ := filepath.Glob(filepath.Join(androidCACerts, "*"))
	added := 0
	for _, f := range files {
		data, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		// Android 10+ 的 cacerts 是 PEM（实测 134 个文件 ParseCertificate 全失败）；
		// 旧版本是裸 DER——两种都吃。
		if bytes.Contains(data, []byte("BEGIN CERTIFICATE")) {
			if pool.AppendCertsFromPEM(data) {
				added++
			}
			continue
		}
		if cert, err := x509.ParseCertificate(data); err == nil {
			pool.AddCert(cert)
			added++
		}
	}
	if added > 0 {
		x509.SetFallbackRoots(pool)
	}
}
