package main

/*
#include <stdlib.h>
*/
import "C"
import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/common/convert"
	M "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"go.yaml.in/yaml/v3"
)

// 只使用节点适配器。订阅中的规则、控制器、监听器及外部文件均不启动。
type request struct {
	Action, Data, Key string
	Index             int
}
type result struct {
	Names       []string
	Port, Delay int
	Error       string
}

var mu sync.Mutex
var listener net.Listener
var selected M.Proxy

// 节点的嵌套选项也可能引用本机证书或其他代理。
func sanitize(value any) {
	switch options := value.(type) {
	case map[string]any:
		for key, item := range options {
			switch strings.ToLower(key) {
			case "dialer-proxy", "interface-name", "routing-mark", "client-fingerprint-file", "client-cert", "client-key", "certificate", "private-key", "ca", "ca-str", "realm-opts":
				delete(options, key)
			default:
				sanitize(item)
			}
		}
	case []any:
		for _, item := range options {
			sanitize(item)
		}
	}
}

func parse(raw string) []map[string]any {
	var config struct {
		Proxies []map[string]any `yaml:"proxies"`
	}
	data := []byte(raw)
	if yaml.Unmarshal(data, &config) != nil || len(config.Proxies) == 0 {
		config.Proxies, _ = convert.ConvertsV2Ray(data)
	}
	var nodes []map[string]any
	for _, node := range config.Proxies {
		switch node["type"] {
		case "ss", "ssr", "trojan", "vmess", "vless", "hysteria2", "hysteria", "tuic", "socks5", "http":
		default:
			continue
		}
		if node["server"] == nil || node["port"] == nil {
			continue
		}
		sanitize(node)
		nodes = append(nodes, node)
		if len(nodes) >= 1024 {
			break
		}
	}
	return nodes
}

func handler(p M.Proxy, key string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" || r.Header.Get("Proxy-Authorization") != "Bearer "+key {
			w.Header().Set("Proxy-Authenticate", "Bearer")
			w.WriteHeader(407)
			return
		}
		h, s, e := net.SplitHostPort(r.Host)
		port, err := strconv.ParseUint(s, 10, 16)
		if e != nil || err != nil || port == 0 || h == "" {
			w.WriteHeader(400)
			return
		}
		meta := &M.Metadata{NetWork: M.TCP, Host: h, DstPort: uint16(port)}
		if ip, err := netip.ParseAddr(h); err == nil {
			meta.Host = ""
			meta.DstIP = ip
		}
		ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
		defer cancel()
		upstream, err := p.DialContext(ctx, meta)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		defer upstream.Close()
		conn, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer conn.Close()
		conn.SetDeadline(time.Time{})
		buf.WriteString("HTTP/1.1 200 Connection established\r\n\r\n")
		if buf.Flush() != nil {
			return
		}
		go func() { io.Copy(upstream, buf.Reader); upstream.Close() }()
		io.Copy(conn, upstream)
	}
}

func stop() {
	if listener != nil {
		listener.Close()
		listener = nil
	}
	if selected != nil {
		selected.Close()
		selected = nil
	}
}
func run(req request) (res result) {
	defer func() {
		if recover() != nil {
			res = result{Error: "无法解析节点参数"}
		}
	}()
	if req.Action == "stop" {
		stop()
		return
	}
	nodes := parse(req.Data)
	if len(nodes) == 0 {
		return result{Error: "未找到支持的节点"}
	}
	if req.Action == "list" {
		for i, n := range nodes {
			name, _ := n["name"].(string)
			if name == "" || strings.Contains(name, "://") {
				name = "节点 " + strconv.Itoa(i+1)
			}
			res.Names = append(res.Names, name)
		}
		return
	}
	if req.Index < 0 || req.Index >= len(nodes) {
		return result{Error: "节点不存在"}
	}
	node := nodes[req.Index]
	node["name"] = "Cove"
	p, err := adapter.ParseProxy(node)
	if err != nil {
		return result{Error: "节点参数不受支持"}
	}
	if req.Action == "delay" {
		defer p.Close()
		ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		delay, err := p.URLTest(ctx, "https://www.gstatic.com/generate_204", nil)
		if err != nil {
			return result{Error: "节点测速失败"}
		}
		res.Delay = int(delay)
		return
	}
	if req.Action != "start" || len(req.Key) < 32 {
		p.Close()
		return result{Error: "启动参数无效"}
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		p.Close()
		return result{Error: "本机端口不可用"}
	}
	stop()
	listener = ln
	selected = p
	server := &http.Server{Handler: handler(p, req.Key), ReadHeaderTimeout: 5 * time.Second, MaxHeaderBytes: 16384}
	go server.Serve(ln)
	res.Port = ln.Addr().(*net.TCPAddr).Port
	return
}

//export Invoke
func Invoke(data unsafe.Pointer, size C.int) *C.char {
	mu.Lock()
	defer mu.Unlock()
	log.SetLevel(log.SILENT)
	var req request
	if json.Unmarshal(C.GoBytes(data, size), &req) != nil {
		return C.CString("{}")
	}
	b, _ := json.Marshal(run(req))
	return C.CString(string(b))
}
func main() {}
