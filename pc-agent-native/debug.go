package main

import (
	"fmt"
	"os"
	"runtime"
	"strings"
)

// handleDebugAction 为 Solbraid 跨平台调试工具箱提供只读结构化诊断（支持 Windows / macOS / Linux）。
func handleDebugAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "os_info")))
	switch act {
	case "os_info":
		host, _ := os.Hostname()
		var cmd string
		switch runtime.GOOS {
		case "windows":
			cmd = "Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture,LastBootUpTime | Format-List; wsl -l -v 2>$null; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>$null"
		case "darwin":
			cmd = "sw_vers && uname -m && pmset -g batt 2>/dev/null; xcode-select -p 2>/dev/null; brew --version 2>/dev/null | head -n 2"
		default:
			cmd = "cat /etc/os-release 2>/dev/null | head -n 8; uname -a; df -h /; nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>/dev/null || true"
		}
		res, _ := runShellCommand(map[string]any{"command": cmd, "timeoutSec": 10})
		out := ""
		if res != nil {
			out = strings.TrimSpace(fmt.Sprint(res["stdout"]))
		}
		return map[string]any{
			"ok":       true,
			"hostname": host,
			"platform": runtime.GOOS,
			"arch":     runtime.GOARCH,
			"cpus":     runtime.NumCPU(),
			"summary":  out,
		}, nil

	case "logs":
		lines := paramInt(params, "lines", 120)
		if lines < 20 {
			lines = 20
		}
		if lines > 300 {
			lines = 300
		}
		source := strings.ToLower(strings.TrimSpace(paramStr(params, "source", "system")))
		var cmd string
		switch runtime.GOOS {
		case "windows":
			logName := "System"
			if source == "application" {
				logName = "Application"
			}
			cmd = fmt.Sprintf("Get-WinEvent -LogName %s -MaxEvents %d | ForEach-Object { $_.TimeCreated.ToString('MM-dd HH:mm:ss') + ' [' + $_.LevelDisplayName + '/' + $_.ProviderName + '] ' + ($_.Message -replace '\\r?\\n',' ') }", logName, lines)
		case "darwin":
			cmd = fmt.Sprintf("log show --last 10m --style compact 2>/dev/null | tail -n %d", lines)
		default:
			if source == "dmesg" {
				cmd = fmt.Sprintf("dmesg 2>/dev/null | tail -n %d", lines)
			} else {
				cmd = fmt.Sprintf("journalctl -n %d --no-pager 2>/dev/null || tail -n %d /var/log/syslog 2>/dev/null", lines, lines)
			}
		}
		res, err := runShellCommand(map[string]any{"command": cmd, "timeoutSec": 15})
		if err != nil {
			return nil, err
		}
		return map[string]any{
			"ok":     true,
			"source": source,
			"text":   fmt.Sprint(res["stdout"]),
		}, nil

	case "ports":
		var cmd string
		switch runtime.GOOS {
		case "windows":
			cmd = "netstat -ano"
		case "darwin":
			cmd = "lsof -nP -iTCP -sTCP:LISTEN"
		default:
			cmd = "ss -tulpn 2>/dev/null || netstat -tulpn 2>/dev/null"
		}
		shellArg := "powershell"
		if runtime.GOOS == "windows" {
			shellArg = "cmd"
		}
		res, err := runShellCommand(map[string]any{"command": cmd, "shell": shellArg, "timeoutSec": 10})
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "platform": runtime.GOOS, "raw": fmt.Sprint(res["stdout"])}, nil

	case "services":
		var cmd string
		switch runtime.GOOS {
		case "windows":
			cmd = "Get-Service | Select-Object -First 80 | ForEach-Object { $_.Name + \"`t\" + $_.Status + \"`t\" + $_.StartType + \"`t\" + $_.DisplayName }"
		case "darwin":
			cmd = "launchctl list | head -n 80"
		default:
			cmd = "systemctl list-units --type=service --no-pager --no-legend 2>/dev/null | head -n 80"
		}
		res, err := runShellCommand(map[string]any{"command": cmd, "timeoutSec": 10})
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "platform": runtime.GOOS, "raw": fmt.Sprint(res["stdout"])}, nil

	case "containers":
		cmd := "docker ps -a --format \"{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}\" 2>/dev/null || podman ps -a --format \"{{.ID}}\t{{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}\" 2>/dev/null"
		if runtime.GOOS == "windows" {
			cmd = "docker ps -a --format \"{{.ID}}`t{{.Names}}`t{{.Image}}`t{{.Status}}`t{{.Ports}}\" 2>$null"
		}
		res, _ := runShellCommand(map[string]any{"command": cmd, "timeoutSec": 10})
		raw := ""
		if res != nil {
			raw = fmt.Sprint(res["stdout"])
		}
		items := make([]map[string]any, 0)
		for _, line := range strings.Split(raw, "\n") {
			parts := strings.Split(strings.TrimRight(line, "\r"), "\t")
			if len(parts) < 4 {
				continue
			}
			ports := ""
			if len(parts) >= 5 {
				ports = strings.TrimSpace(parts[4])
			}
			items = append(items, map[string]any{
				"id":     strings.TrimSpace(parts[0]),
				"name":   strings.TrimSpace(parts[1]),
				"image":  strings.TrimSpace(parts[2]),
				"status": strings.TrimSpace(parts[3]),
				"ports":  ports,
			})
		}
		return map[string]any{"ok": true, "containers": items}, nil

	default:
		return nil, fmt.Errorf("未知调试动作：%s", act)
	}
}
