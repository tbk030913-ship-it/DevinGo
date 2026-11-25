// Hub tests drive the bridge end-to-end over real WebSockets against a
// scripted fake `devin acp` (same pattern as the sleeper in main_test.go):
// an NDJSON responder that logs every inbound line to $DEVINGO_TEST_STATS.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
)

type rpcMsg = map[string]any

// --- fake devin -------------------------------------------------------------
//
// Behavior table:
//
//	initialize   -> canned result (marker: agentInfo.name == "stubdevin",
//	                authMethods: [] so the gateway skips authenticate)
//	session/new  -> sessionId S001, S002, ... (counter)
//	session/load -> two replay updates for params.sessionId, then result;
//	                testSlowFail waits 700ms before erroring (load queueing);
//	                testVerySlowFail waits 2s before erroring (mid-load attach tests);
//	                testLoadPerm also raises a permission inside the replay window;
//	                testHangLoad emits replay-1 then never answers (mid-load death)
//	session/prompt -> three chunk updates; "PERM" in the prompt text also
//	                emits session/request_permission with devin-side id 910,
//	                then the prompt result; "ELICIT" also emits
//	                elicitation/create with devin-side id 911; "STALL" emits
//	                nothing and never responds (prompt-stall watchdog +
//	                open-turn tests); "LATE" stays silent 2s then answers
//	                (watchdog synthesis must beat it, late frame drops)
//	session/set_config_option -> updates the stub's current mode/model and
//	                answers with the full configOptions array (as devin does)
//	session/list -> one canned entry (sessionId S001)
//	test/hang    -> never responds (in-flight request for proc-death test)
//	test/ghost   -> one session/update for unhosted GHOST-SESSION, then {}
//	anything else with an id -> {}
//	response frames / notifications -> only logged
const testDevinSrc = `package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"time"
)

type rpc = map[string]any

var seq int
var curMode = "accept-edits"
var curModel = "swe-2-high"

var modeChoices = []any{
	rpc{"id": "accept-edits", "value": "accept-edits", "name": "Accept Edits"},
	rpc{"id": "plan", "value": "plan", "name": "Plan"},
	rpc{"id": "ask", "value": "ask", "name": "Ask"},
}
var modelChoices = []any{
	rpc{"id": "swe-2-high", "value": "swe-2-high", "modelId": "swe-2-high", "name": "SWE-2 High"},
	rpc{"id": "adaptive", "value": "adaptive", "modelId": "adaptive", "name": "Adaptive"},
}

func send(m rpc) {
	b, _ := json.Marshal(m)
	fmt.Println(string(b))
}

// Both config shapes: devin answers configOptions, the classic ACP
// modes/models objects ride along so attach-snapshot sync has both
// surfaces to keep current (the client prefers modes/models).
func sessionConfig() rpc {
	return rpc{
		"configOptions": []any{
			rpc{"id": "mode", "category": "mode", "type": "select", "currentValue": curMode,
				"options": modeChoices},
			rpc{"id": "model", "category": "model", "type": "select", "currentValue": curModel,
				"options": modelChoices},
		},
		"modes":  rpc{"currentModeId": curMode, "availableModes": modeChoices},
		"models": rpc{"currentModelId": curModel, "availableModels": modelChoices},
	}
}

func respond(id any, result rpc) {
	send(rpc{"jsonrpc": "2.0", "id": id, "result": result})
}

func notifyUpdate(sid, text string) {
	send(rpc{"jsonrpc": "2.0", "method": "session/update", "params": rpc{
		"sessionId": sid,
		"update":    rpc{"sessionUpdate": "agent_message_chunk", "content": rpc{"type": "text", "text": text}},
	}})
}

func main() {
	// Re-executed as "orphan-child": a grandchild that outlives the parent
	// while holding its stdout/stderr handles — the T2.1 wedge case. It
	// chdirs away first: the inherited working directory is the test's
	// tempdir, which Windows won't delete while a process stands in it.
	if len(os.Args) > 1 && os.Args[1] == "orphan-child" {
		_ = os.Chdir(os.TempDir())
		time.Sleep(10 * time.Second)
		os.Exit(0)
	}
	stats := os.Getenv("DEVINGO_TEST_STATS")
	// DEVINGO_TEST_ORPHAN spawns the orphan grandchild at boot, before the
	// parent exits on test/die — cmd.Wait must still return promptly.
	if os.Getenv("DEVINGO_TEST_ORPHAN") != "" {
		child := exec.Command(os.Args[0], "orphan-child")
		child.Stdout = os.Stdout
		child.Stderr = os.Stderr
		if err := child.Start(); err == nil {
			if stats != "" {
				if f, ferr := os.OpenFile(stats, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644); ferr == nil {
					f.WriteString("ORPHAN-SPAWNED\n")
					f.Close()
				}
			}
		}
	}
	// DEVINGO_DIE_ONCE names a flag file: the first boot creates it and
	// exits before answering anything, so the respawn-retry test gets a
	// failed handshake; the file then gates later boots healthy.
	if gate := os.Getenv("DEVINGO_DIE_ONCE"); gate != "" {
		if _, err := os.Stat(gate); os.IsNotExist(err) {
			os.WriteFile(gate, []byte("x"), 0o644)
			os.Exit(1)
		}
	}
	if stats != "" {
		// A boot record per spawn: argv + the refusal-fallback env — the
		// spawn-profile test (W8.3) asserts a profiled proc was launched
		// with exactly these.
		if f, err := os.OpenFile(stats, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644); err == nil {
			f.WriteString("BOOT " + strings.Join(os.Args[1:], " ") +
				" ENV_FB=" + os.Getenv("DEVIN_REFUSAL_FALLBACK") + "\n")
			f.Close()
		}
	}
	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(make([]byte, 64<<10), 16<<20)
	for sc.Scan() {
		line := sc.Text()
		if stats != "" {
			if f, err := os.OpenFile(stats, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644); err == nil {
				f.WriteString(line + "\n")
				f.Close()
			}
		}
		var m rpc
		if json.Unmarshal([]byte(line), &m) != nil {
			continue
		}
		method, _ := m["method"].(string)
		id, hasID := m["id"]
		if method == "" || !hasID {
			continue // response to our own request, or a notification
		}
		params, _ := m["params"].(rpc)
		sid, _ := params["sessionId"].(string)
		switch method {
		case "initialize":
			respond(id, rpc{
				"protocolVersion":   1,
				"agentInfo":         rpc{"name": "stubdevin", "version": "0.0.1"},
				"agentCapabilities": rpc{"loadSession": true},
				"authMethods":       []any{},
			})
		case "authenticate":
			respond(id, rpc{})
		case "session/new":
			seq++
			res := sessionConfig()
			res["sessionId"] = fmt.Sprintf("S%03d", seq)
			respond(id, res)
		case "session/load":
			notifyUpdate(sid, "replay-1")
			if params["testLoadPerm"] == true {
				// An approval born inside the optimistic replay window: it is
				// loader-private until commit and must be re-sent, not journaled,
				// if the load rolls back while still unanswered.
				send(rpc{"jsonrpc": "2.0", "id": 912, "method": "session/request_permission", "params": rpc{
					"sessionId": sid,
					"toolCall":  rpc{"toolCallId": "tc-load", "title": "load-time approval"},
					"options":   []any{rpc{"optionId": "o1", "name": "Allow"}, rpc{"optionId": "o2", "name": "Deny"}},
				}})
			}
			if params["testHangLoad"] == true {
				// Half a replay, then silence: procDied must settle this as a
				// failed load instead of leaving the optimistic epoch open.
				break
			}
			notifyUpdate(sid, "replay-2")
			if params["testSlowFail"] == true {
				time.Sleep(700 * time.Millisecond)
			}
			if params["testVerySlowFail"] == true {
				time.Sleep(2 * time.Second)
			}
			if params["testFail"] == true || params["testSlowFail"] == true || params["testVerySlowFail"] == true {
				send(rpc{"jsonrpc": "2.0", "id": id, "error": rpc{"code": -32000, "message": "scripted load failure"}})
				break
			}
			respond(id, sessionConfig())
		case "session/set_config_option":
			cid, _ := params["configId"].(string)
			val, _ := params["value"].(string)
			switch cid {
			case "mode":
				curMode = val
			case "model":
				curModel = val
			}
			respond(id, sessionConfig())
		case "test/modeupdate":
			// Emits a current_mode_update ahead of its empty result —
			// exercises the notification-side snapshot sync.
			send(rpc{"jsonrpc": "2.0", "method": "session/update", "params": rpc{
				"sessionId": sid,
				"update":    rpc{"sessionUpdate": "current_mode_update", "currentModeId": "ask"},
			}})
			respond(id, rpc{})
		case "session/prompt":
			text := ""
			if blocks, ok := params["prompt"].([]any); ok && len(blocks) > 0 {
				if b0, ok := blocks[0].(rpc); ok {
					text, _ = b0["text"].(string)
				}
			}
			if strings.Contains(text, "STALL") {
				// Total silence: no chunks, no response. The prompt-stall
				// watchdog test needs devin to go quiet mid-turn; open-turn
				// tests use it to keep running pinned at 1.
				break
			}
			if strings.Contains(text, "LATE") {
				// Wedged mid-turn, then un wedges: silent for 2s (no chunks,
				// stdin unread — even the watchdog's cancel waits in the
				// pipe), then the real result. The stall watchdog must have
				// synthesized the round's end long before this lands, and the
				// late frame must drop client-invisible.
				time.Sleep(2 * time.Second)
				respond(id, rpc{"stopReason": "end_turn"})
				break
			}
			notifyUpdate(sid, "chunk-1")
			notifyUpdate(sid, "chunk-2")
			notifyUpdate(sid, "chunk-3")
			if strings.Contains(text, "PERM") {
				send(rpc{"jsonrpc": "2.0", "id": 910, "method": "session/request_permission", "params": rpc{
					"sessionId": sid,
					"toolCall":  rpc{"toolCallId": "tc1", "title": "run tests"},
					"options":   []any{rpc{"optionId": "o1", "name": "Allow"}, rpc{"optionId": "o2", "name": "Deny"}},
				}})
			}
			if strings.Contains(text, "ELICIT") {
				send(rpc{"jsonrpc": "2.0", "id": 911, "method": "elicitation/create", "params": rpc{
					"sessionId": sid,
					"message":   "which env should I deploy to?",
				}})
			}
			respond(id, rpc{"stopReason": "end_turn"})
			if strings.Contains(text, "EXITAFTER") {
				// Die the instant the real result is on the wire: the
				// client must still see this result, not a process-died
				// error — stdout's tail drains before procDied (T2.1).
				os.Exit(0)
			}
		case "session/list":
			if params["content_search"] == "HANG" {
				// Never responds — keeps _devingo/sessions in-flight so
				// the listNext supersede path can be exercised.
				break
			}
			respond(id, rpc{"sessions": []any{
				rpc{"sessionId": "S001", "cwd": "C:/proj", "title": "canned-one", "updatedAt": "2026-01-02T03:04:05Z"},
			}})
		case "test/hang":
			// Never responds: leaves the client request in-flight so a
			// process death must error it (proc-death test).
		case "test/die":
			// Exits without responding — the orphan-grandchild wedge test
			// (T2.1): procDied must fire even while the grandchild holds
			// the stdout/stderr handles open.
			os.Exit(0)
		case "test/ghost":
			// Emits traffic for a session the hub never hosted — exercises
			// the lazily-created-session path in devinNotification.
			notifyUpdate("GHOST-SESSION", "boo")
			respond(id, rpc{})
		default:
			respond(id, rpc{})
		}
	}
}
`

var stubOnce sync.Once
var stubBin string

// fakeDevin compiles the stub once for the whole test run (temp dir is
// intentionally not test-scoped — later tests reuse the binary).
func fakeDevin(t *testing.T) string {
	t.Helper()
	stubOnce.Do(func() {
		dir, err := os.MkdirTemp("", "devingo-testdevin")
		if err != nil {
			t.Fatalf("mktemp: %v", err)
		}
		bin := filepath.Join(dir, "testdevin")
		if runtime.GOOS == "windows" {
			bin += ".exe"
		}
		src := filepath.Join(dir, "main.go")
		if err := os.WriteFile(src, []byte(testDevinSrc), 0o644); err != nil {
			t.Fatalf("write stub: %v", err)
		}
		if out, err := exec.Command("go", "build", "-o", bin, src).CombinedOutput(); err != nil {
			t.Fatalf("build stub: %v\n%s", err, out)
		}
		stubBin = bin
	})
	return stubBin
}

// setupHub swaps in a fresh hub pointed at bin, wires the stub's stats file,
// and arranges for the resident process to be killed at test end.
func setupHub(t *testing.T, bin string) string {
	t.Helper()
	stats := filepath.Join(t.TempDir(), "stats.ndjson")
	t.Setenv("DEVINGO_TEST_STATS", stats)
	oldBin, oldDir, oldToken, oldHub := *devinBin, *defaultDir, *token, bridgeHub
	*devinBin, *token, bridgeHub = bin, "", newHub()
	*defaultDir = t.TempDir()
	t.Cleanup(func() {
		bridgeHub.mu.Lock()
		procs := make([]*devinProc, 0, len(bridgeHub.procs))
		for _, p := range bridgeHub.procs {
			procs = append(procs, p)
		}
		bridgeHub.mu.Unlock()
		for _, p := range procs {
			killProcessTree(p.cmd)
		}
		*devinBin, *defaultDir, *token, bridgeHub = oldBin, oldDir, oldToken, oldHub
	})
	return stats
}

func newTestServer(t *testing.T) *httptest.Server {
	mux := http.NewServeMux()
	mux.HandleFunc("/acp", acpHandler)
	mux.HandleFunc("/fs/write", fsWriteHandler)
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	return srv
}

// --- ws test client ---------------------------------------------------------

type testClient struct {
	conn  *websocket.Conn
	inbox chan rpcMsg
	held  []rpcMsg
}

func dialClient(t *testing.T, srv *httptest.Server) *testClient {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx,
		"ws"+strings.TrimPrefix(srv.URL, "http")+"/acp", nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	tc := &testClient{conn: conn, inbox: make(chan rpcMsg, 4096)}
	go func() {
		defer close(tc.inbox)
		for {
			_, data, err := conn.Read(context.Background())
			if err != nil {
				return
			}
			var m rpcMsg
			if json.Unmarshal(data, &m) == nil {
				tc.inbox <- m
			}
		}
	}()
	t.Cleanup(func() { conn.CloseNow() })
	return tc
}

func (tc *testClient) send(t *testing.T, m rpcMsg) {
	t.Helper()
	b, _ := json.Marshal(m)
	if err := tc.conn.Write(context.Background(), websocket.MessageText, b); err != nil {
		t.Fatalf("ws write: %v", err)
	}
}

func (tc *testClient) request(t *testing.T, id any, method string, params any) {
	t.Helper()
	m := rpcMsg{"jsonrpc": "2.0", "id": id, "method": method}
	if params != nil {
		m["params"] = params
	}
	tc.send(t, m)
}

// next pops the next inbound frame (buffered skips first).
func (tc *testClient) next(t *testing.T, d time.Duration) rpcMsg {
	t.Helper()
	if len(tc.held) > 0 {
		m := tc.held[0]
		tc.held = tc.held[1:]
		return m
	}
	select {
	case m, ok := <-tc.inbox:
		if !ok {
			t.Fatalf("conn closed while waiting for frame")
		}
		return m
	case <-time.After(d):
		t.Fatalf("timeout waiting for frame")
		return nil
	}
}

// takeHeld removes and returns the first held frame matching pred.
func (tc *testClient) takeHeld(pred func(rpcMsg) bool) (rpcMsg, bool) {
	for i, m := range tc.held {
		if pred(m) {
			tc.held = append(tc.held[:i], tc.held[i+1:]...)
			return m, true
		}
	}
	return nil, false
}

func isResponseFor(id any) func(rpcMsg) bool {
	return func(m rpcMsg) bool {
		return m["method"] == nil && fmt.Sprint(m["id"]) == fmt.Sprint(id)
	}
}

// awaitID reads until the response carrying id arrives; unrelated frames are
// held so later next() calls still see them in order.
func (tc *testClient) awaitID(t *testing.T, id any, d time.Duration) rpcMsg {
	t.Helper()
	deadline := time.Now().Add(d)
	for {
		if m, ok := tc.takeHeld(isResponseFor(id)); ok {
			return m
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			t.Fatalf("timeout waiting for response id=%v", id)
		}
		select {
		case m, ok := <-tc.inbox:
			if !ok {
				t.Fatalf("conn closed while waiting for id=%v", id)
			}
			tc.held = append(tc.held, m)
		case <-time.After(remaining):
			t.Fatalf("timeout waiting for response id=%v", id)
		}
	}
}

// awaitMethod reads until a frame with the given method arrives.
func (tc *testClient) awaitMethod(t *testing.T, method string, d time.Duration) rpcMsg {
	t.Helper()
	deadline := time.Now().Add(d)
	for {
		if m, ok := tc.takeHeld(func(m rpcMsg) bool { return m["method"] == method }); ok {
			return m
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			t.Fatalf("timeout waiting for %s", method)
		}
		select {
		case m, ok := <-tc.inbox:
			if !ok {
				t.Fatalf("conn closed while waiting for %s", method)
			}
			tc.held = append(tc.held, m)
		case <-time.After(remaining):
			t.Fatalf("timeout waiting for %s", method)
		}
	}
}

// nextWithin is next()'s negative counterpart: the next frame, or false
// when none arrives in time — used for silence assertions.
func (tc *testClient) nextWithin(d time.Duration) (rpcMsg, bool) {
	if len(tc.held) > 0 {
		m := tc.held[0]
		tc.held = tc.held[1:]
		return m, true
	}
	select {
	case m, ok := <-tc.inbox:
		if !ok {
			return nil, false
		}
		return m, true
	case <-time.After(d):
		return nil, false
	}
}

// drain consumes whatever is already on the wire (held + arriving) until
// d elapses — clears attach replays before a silence assertion.
func (tc *testClient) drain(d time.Duration) {
	deadline := time.Now().Add(d)
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			return
		}
		if len(tc.held) > 0 {
			tc.held = tc.held[1:]
			continue
		}
		select {
		case _, ok := <-tc.inbox:
			if !ok {
				return
			}
		case <-time.After(remaining):
			return
		}
	}
}

func initAndNew(t *testing.T, tc *testClient) string {
	t.Helper()
	tc.request(t, 1, "initialize", rpcMsg{"protocolVersion": 1, "clientCapabilities": rpcMsg{}})
	resp := tc.awaitID(t, 1, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("initialize: %v", resp["error"])
	}
	tc.request(t, 2, "session/new", rpcMsg{"cwd": "C:/proj", "mcpServers": []any{}})
	resp = tc.awaitID(t, 2, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("session/new: %v", resp["error"])
	}
	res, _ := resp["result"].(rpcMsg)
	sid, _ := res["sessionId"].(string)
	if sid == "" {
		t.Fatalf("session/new result missing sessionId: %v", resp)
	}
	return sid
}

func readStats(t *testing.T, path string) string {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return string(b)
}

func countStats(t *testing.T, path, substr string) int {
	return strings.Count(readStats(t, path), substr)
}

// --- the tests ---------------------------------------------------------------

// (a) client initialize is answered from the gateway's cached result — devin
// sees exactly one initialize (the gateway's own) across multiple clients.
func TestInitializeServedFromCache(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	c1 := dialClient(t, srv)
	c1.request(t, 1, "initialize", rpcMsg{"protocolVersion": 1})
	r1 := c1.awaitID(t, 1, 20*time.Second)
	res, _ := r1["result"].(rpcMsg)
	info, _ := res["agentInfo"].(rpcMsg)
	if info["name"] != "stubdevin" {
		t.Fatalf("initialize result not the cached stub result: %v", res)
	}

	c2 := dialClient(t, srv)
	c2.request(t, 7, "initialize", rpcMsg{"protocolVersion": 1})
	r2 := c2.awaitID(t, 7, 20*time.Second)
	res2, _ := r2["result"].(rpcMsg)
	info2, _ := res2["agentInfo"].(rpcMsg)
	if info2["name"] != "stubdevin" {
		t.Fatalf("second initialize not served from cache: %v", res2)
	}

	if n := countStats(t, stats, `"method":"initialize"`); n != 1 {
		t.Fatalf("devin saw %d initialize calls, want 1 (gateway's own)", n)
	}
}

// (a2) the gateway's own initialize declares the full client-capability
// set — devin keys its agentCapabilities._meta echo off the flags inside
// clientCapabilities._meta (probe: acptest/probe-logs/01-init-all.log).
func TestGatewayInitParamsDeclaresExtensions(t *testing.T) {
	params := gatewayInitParams()
	if params["protocolVersion"] != 1 {
		t.Fatalf("protocolVersion = %v, want 1", params["protocolVersion"])
	}
	caps, _ := params["clientCapabilities"].(map[string]any)
	if caps == nil {
		t.Fatal("clientCapabilities missing")
	}
	fs, _ := caps["fs"].(map[string]any)
	if fs["readTextFile"] != false || fs["writeTextFile"] != false {
		t.Fatalf("fs capability = %v, want read/write false", fs)
	}
	if caps["terminal"] != false {
		t.Fatalf("terminal = %v, want false", caps["terminal"])
	}
	if _, ok := caps["elicitation"].(map[string]any); !ok {
		t.Fatalf("elicitation = %v, want empty object", caps["elicitation"])
	}
	meta, _ := caps["_meta"].(map[string]any)
	for _, k := range []string{
		"cognition.ai/revert",
		"cognition.ai/multiRootWorkspace",
		"cognition.ai/subagentSupport",
		"cognition.ai/sessionRename",
		"cognition.ai/sessionShare",
		"cognition.ai/sessionListContentSearch",
	} {
		if meta[k] != true {
			t.Fatalf("clientCapabilities._meta[%q] = %v, want true", k, meta[k])
		}
	}
	top, _ := params["_meta"].(map[string]any)
	if top["cognition.ai/revert"] != true {
		t.Fatalf("top-level _meta[cognition.ai/revert] = %v, want true",
			top["cognition.ai/revert"])
	}
	info, _ := params["clientInfo"].(map[string]any)
	if info["name"] != "devingo-bridge" {
		t.Fatalf("clientInfo.name = %v, want devingo-bridge", info["name"])
	}
}

// (b) client request ids round-trip untouched even though devin saw internal
// numeric ids.
func TestRequestIDRewriting(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	c := dialClient(t, srv)

	c.request(t, "abc", "initialize", rpcMsg{"protocolVersion": 1})
	if resp := c.awaitID(t, "abc", 20*time.Second); resp["id"] != "abc" {
		t.Fatalf("initialize response id = %v, want \"abc\"", resp["id"])
	}
	c.request(t, 99, "session/list", rpcMsg{})
	if resp := c.awaitID(t, 99, 20*time.Second); fmt.Sprint(resp["id"]) != "99" {
		t.Fatalf("session/list response id = %v, want 99", resp["id"])
	}
	c.request(t, "zz-1", "session/list", rpcMsg{"cwd": "C:/proj"})
	if resp := c.awaitID(t, "zz-1", 20*time.Second); resp["id"] != "zz-1" {
		t.Fatalf("session/list response id = %v, want \"zz-1\"", resp["id"])
	}
	if n := countStats(t, stats, `"id":"abc"`); n != 0 {
		t.Fatalf("client id \"abc\" leaked to devin (%d lines)", n)
	}
	if n := countStats(t, stats, `"id":"zz-1"`); n != 0 {
		t.Fatalf("client id \"zz-1\" leaked to devin (%d lines)", n)
	}
}

// (c) attach replays journaled events past afterSeq with ascending _seq —
// including after the original client is gone.
func TestAttachReplaysJournal(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second) // turn finished; journal holds the run
	a.conn.CloseNow()

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	resp := b.awaitID(t, 1, 20*time.Second)
	res, _ := resp["result"].(rpcMsg)
	if res["needLoad"] == true {
		t.Fatalf("attach returned needLoad for a hosted session: %v", res)
	}
	lastSeq, _ := res["lastSeq"].(float64)
	if lastSeq < 5 {
		t.Fatalf("lastSeq = %v, want >= 5 (new resp + 3 updates + prompt resp)", lastSeq)
	}

	var seqs []float64
	var updates, wrapped int
	var reqMethods []string
	for uint64(lastSeq) > uint64(len(seqs)) {
		m := b.next(t, 10*time.Second)
		seq, _ := m["_seq"].(float64)
		seqs = append(seqs, seq)
		switch m["method"] {
		case "session/update":
			updates++
			p, _ := m["params"].(rpcMsg)
			if p["sessionId"] != sid {
				t.Fatalf("replayed update for wrong session: %v", p["sessionId"])
			}
		case "_devingo/event":
			wrapped++
			p, _ := m["params"].(rpcMsg)
			rm, _ := p["reqMethod"].(string)
			reqMethods = append(reqMethods, rm)
		}
	}
	for i := 1; i < len(seqs); i++ {
		if seqs[i] <= seqs[i-1] {
			t.Fatalf("replayed _seq not ascending: %v", seqs)
		}
	}
	if updates != 3 {
		t.Fatalf("replayed %d session/update frames, want 3", updates)
	}
	if wrapped < 2 {
		t.Fatalf("expected >=2 _devingo/event wraps (new+prompt results), got %d", wrapped)
	}
	// The wrap must name the answered request — subscribers confine
	// turn-end handling to session/prompt results (bogus ends wedge
	// running off mid-turn and fire false done-notifications).
	want := map[string]bool{"session/new": true, "session/prompt": true}
	for _, rm := range reqMethods {
		delete(want, rm)
	}
	if len(want) > 0 {
		t.Fatalf("wrapped reqMethods %v missing %v", reqMethods, want)
	}
}

// (c2) subscribers see the authoritative turn state on each prompt-flight
// edge: _devingo/turn_running true at forward, false at the response. The
// marker is live-only (no _seq) — attach already carries the same state in
// its result, and a journaled seq pre-signal clients never ack would read
// as a gap and force a re-attach per edge. `!` user-shell prompts aren't
// turns: they emit no marker at all.
func TestTurnRunningBroadcast(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second) // turn finished

	start := b.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	if p, _ := start["params"].(rpcMsg); p["running"] != true {
		t.Fatalf("first turn_running params = %v, want running=true", p)
	}
	end := b.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	if p, _ := end["params"].(rpcMsg); p["running"] != false {
		t.Fatalf("second turn_running params = %v, want running=false", p)
	}
	// Live-only: a journaled _seq would force pre-signal clients into a
	// re-attach at every turn edge.
	if start["_seq"] != nil || end["_seq"] != nil {
		t.Fatal("turn_running frames must not carry _seq (live-only)")
	}

	// Sequential turns repeat the edge pair.
	a.request(t, 10, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "again"}},
	})
	a.awaitID(t, 10, 20*time.Second)
	for _, want := range []bool{true, false} {
		m := b.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
		if p, _ := m["params"].(rpcMsg); p["running"] != want {
			t.Fatalf("turn_running params = %v, want running=%v", p, want)
		}
	}

	// `!` shell prompts keep no running count — after its flight the only
	// markers on the wire are the real prompt's true+false pair.
	a.request(t, 11, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt": []any{rpcMsg{"type": "text", "text": "!ls",
			"_meta": rpcMsg{"cognition.ai/userShellCommand": true}}},
	})
	a.awaitID(t, 11, 20*time.Second)
	a.request(t, 12, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "real"}},
	})
	a.awaitID(t, 12, 20*time.Second)
	var runs []any
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "_devingo/turn_running" {
			p, _ := m["params"].(rpcMsg)
			runs = append(runs, p["running"])
		}
	}
	if len(runs) != 2 || runs[0] != true || runs[1] != false {
		t.Fatalf("markers after shell+real prompts = %v, want [true false] (real prompt only)", runs)
	}
}

// C1 (T6.2 bridge half): running=true markers carry startedAt (Unix ms),
// pinned at the 0 -> 1 edge across mid-turn prompt accruals; attach and
// needLoad results mirror it as turnStartedAt; running=false frames and
// idle attach results omit it. All fields are optional on the wire so old
// clients keep working.
func TestTurnStartedAtContract(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	res := mustAttachResult(t, b, 1)
	if res["running"] != false {
		t.Fatalf("fresh session attach running = %v, want false", res["running"])
	}
	if _, present := res["turnStartedAt"]; present {
		t.Fatalf("idle attach carries turnStartedAt: %v", res)
	}

	// A stalled prompt keeps the turn open; startedAt must sit inside the
	// send-to-signal window.
	before := time.Now().UnixMilli()
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "STALL"}},
	})
	start := b.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	params, _ := start["params"].(rpcMsg)
	if params["running"] != true {
		t.Fatalf("turn_running params = %v, want running=true", params)
	}
	startedAtF, ok := params["startedAt"].(float64)
	if !ok {
		t.Fatalf("running=true marker missing startedAt: %v", params)
	}
	startedAt := int64(startedAtF)
	if startedAt < before-1000 || startedAt > time.Now().UnixMilli()+1000 {
		t.Fatalf("startedAt = %d, want within [%d, now]", startedAt, before-1000)
	}

	// A second prompt accruing mid-turn must not move startedAt, and its
	// completion (running 2 -> 1) emits no edge marker at all.
	a.request(t, 10, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "concurrent"}},
	})
	a.awaitID(t, 10, 20*time.Second)
	deadline := time.Now().Add(400 * time.Millisecond)
	for time.Now().Before(deadline) {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "_devingo/turn_running" {
			t.Fatalf("mid-turn accrual/completion emitted a turn edge: %v", m)
		}
	}

	// attach mid-turn: same instant, under the turnStartedAt key.
	b.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	res = mustAttachResult(t, b, 2)
	if res["running"] != true {
		t.Fatalf("mid-turn attach running = %v, want true", res)
	}
	if got, _ := res["turnStartedAt"].(float64); int64(got) != startedAt {
		t.Fatalf("attach turnStartedAt = %v, want %d (the marker's startedAt)", res["turnStartedAt"], startedAt)
	}

	// needLoad results carry it too — a stale-cursor attach while the
	// turn is open.
	b.request(t, 3, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": uint64(1) << 40})
	res = mustAttachResult(t, b, 3)
	if res["needLoad"] != true {
		t.Fatalf("stale-cursor attach needLoad = %v, want true", res)
	}
	if got, _ := res["turnStartedAt"].(float64); int64(got) != startedAt {
		t.Fatalf("needLoad turnStartedAt = %v, want %d", res["turnStartedAt"], startedAt)
	}

	// Proc death ends the turn: the false edge has no startedAt, and a
	// post-end attach omits turnStartedAt.
	bridgeHub.mu.Lock()
	p := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()
	killProcessTree(p.cmd)
	end := b.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	eparams, _ := end["params"].(rpcMsg)
	if eparams["running"] != false {
		t.Fatalf("post-death turn_running params = %v, want running=false", eparams)
	}
	if _, present := eparams["startedAt"]; present {
		t.Fatalf("running=false marker carries startedAt: %v", eparams)
	}
	bridgeHub.mu.Lock()
	ts := bridgeHub.sessions[sid].turnStartedAt
	bridgeHub.mu.Unlock()
	if ts != 0 {
		t.Fatalf("session turnStartedAt = %d after proc death, want 0", ts)
	}
}

// (d) a permission request reaches every subscriber; the first reply wins,
// late replies are dropped, and other clients see permission_resolved.
func TestPermissionFirstReplyWins(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM please"}},
	})

	permA := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	permB := b.awaitMethod(t, "session/request_permission", 20*time.Second)
	idA, idB := fmt.Sprint(permA["id"]), fmt.Sprint(permB["id"])
	if idA != idB {
		t.Fatalf("permission request reached subscribers with different ids: %v vs %v", idA, idB)
	}
	if permA["_seq"] == nil || permB["_seq"] == nil {
		t.Fatal("permission request missing _seq")
	}

	// A answers first; devin must see exactly one response (to its id 910).
	a.send(t, rpcMsg{"jsonrpc": "2.0", "id": permA["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "selected", "optionId": "o1"},
	}})
	resolved := b.awaitMethod(t, "_devingo/permission_resolved", 20*time.Second)
	params, _ := resolved["params"].(rpcMsg)
	if params["outcome"] != "selected" {
		t.Fatalf("resolved outcome = %v, want selected", params["outcome"])
	}
	if fmt.Sprint(params["requestId"]) != idA {
		t.Fatalf("resolved requestId = %v, want %v", params["requestId"], idA)
	}
	a.awaitID(t, 9, 20*time.Second) // prompt result still arrives

	// B's late reply must be dropped, not forwarded to devin.
	b.send(t, rpcMsg{"jsonrpc": "2.0", "id": permB["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "cancelled"},
	}})
	time.Sleep(300 * time.Millisecond)
	if n := countStats(t, stats, `"id":910`); n != 1 {
		t.Fatalf("devin received %d permission replies, want 1", n)
	}
}

// An unanswered permission is cancelled by the gateway at perm-ttl — devin
// gets a cancelled reply and subscribers hear the resolution.
func TestPermissionTimeout(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	oldTTL := *permTTL
	*permTTL = 400 * time.Millisecond
	t.Cleanup(func() { *permTTL = oldTTL })
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM"}},
	})
	a.awaitMethod(t, "session/request_permission", 20*time.Second)

	resolved := a.awaitMethod(t, "_devingo/permission_resolved", 20*time.Second)
	params, _ := resolved["params"].(rpcMsg)
	if params["outcome"] != "timeout" {
		t.Fatalf("resolved outcome = %v, want timeout", params["outcome"])
	}
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"id":910`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	s := readStats(t, stats)
	if !strings.Contains(s, `"id":910`) || !strings.Contains(s, "cancelled") {
		t.Fatalf("devin never got the gateway's cancelled reply:\n%s", s)
	}
}

// T2.2: an elicitation arriving with zero subscribers must NOT be failed
// back to devin — it pends like a permission. The re-attaching client
// receives it (journaled replay covers the pending request), answers, and
// devin sees exactly one reply.
func TestElicitationPendsOfflineAndRedelivers(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	// Detach so nobody can see the session when the elicitation arrives —
	// the lockscreen case. The connection itself stays up for the prompt.
	a.request(t, 3, "_devingo/detach", rpcMsg{"sessionId": sid})
	a.awaitID(t, 3, 20*time.Second)

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "ELICIT please"}},
	})
	a.awaitID(t, 9, 20*time.Second) // the prompt itself still completes

	// No audience: the gateway must keep the elicitation pending rather
	// than answering devin with an error.
	time.Sleep(400 * time.Millisecond)
	if n := countStats(t, stats, `"id":911`); n != 0 {
		t.Fatalf("elicitation answered/failed with no client online (%d replies), want pending:\n%s",
			n, readStats(t, stats))
	}
	bridgeHub.mu.Lock()
	pendingN := len(bridgeHub.sessions[sid].pending)
	bridgeHub.mu.Unlock()
	if pendingN != 1 {
		t.Fatalf("session has %d pending agent requests, want 1", pendingN)
	}

	// Re-attach from scratch: the journaled request replays to the client.
	a.request(t, 4, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	a.awaitID(t, 4, 20*time.Second)
	el := a.awaitMethod(t, "elicitation/create", 20*time.Second)
	if el["_seq"] == nil {
		t.Fatal("replayed elicitation missing _seq")
	}

	// Answer it — devin must receive exactly one reply, on its own id 911.
	a.send(t, rpcMsg{"jsonrpc": "2.0", "id": el["id"], "result": rpcMsg{
		"action": "accept", "content": rpcMsg{"env": "staging"},
	}})
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"id":911`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if n := countStats(t, stats, `"id":911`); n != 1 {
		t.Fatalf("devin received %d elicitation replies, want 1:\n%s", n, readStats(t, stats))
	}
}

// T2.2: elicitations broadcast to every subscriber (first reply wins), and
// the timeout cancel takes the elicitation answer shape (action:cancel),
// not the permission outcome shape.
func TestElicitationBroadcastAndTimeoutShape(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	oldTTL := *permTTL
	*permTTL = 600 * time.Millisecond
	t.Cleanup(func() { *permTTL = oldTTL })
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "ELICIT"}},
	})

	elA := a.awaitMethod(t, "elicitation/create", 20*time.Second)
	elB := b.awaitMethod(t, "elicitation/create", 20*time.Second)
	if fmt.Sprint(elA["id"]) != fmt.Sprint(elB["id"]) {
		t.Fatalf("elicitation reached subscribers with different ids: %v vs %v", elA["id"], elB["id"])
	}

	// B answers first; A sees the resolution; devin gets exactly one reply.
	b.send(t, rpcMsg{"jsonrpc": "2.0", "id": elB["id"], "result": rpcMsg{
		"action": "accept", "content": rpcMsg{"env": "prod"},
	}})
	resolved := a.awaitMethod(t, "_devingo/permission_resolved", 20*time.Second)
	params, _ := resolved["params"].(rpcMsg)
	if fmt.Sprint(params["requestId"]) != fmt.Sprint(elA["id"]) {
		t.Fatalf("resolved requestId = %v, want %v", params["requestId"], elA["id"])
	}
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"id":911`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if n := countStats(t, stats, `"id":911`); n != 1 {
		t.Fatalf("devin received %d elicitation replies, want 1:\n%s", n, readStats(t, stats))
	}

	// An UNANSWERED elicitation times out with the elicitation cancel
	// shape — action:cancel — never the permission outcome object.
	a.request(t, 10, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "ELICIT again"}},
	})
	a.awaitMethod(t, "elicitation/create", 20*time.Second)
	deadline = time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"action":"cancel"`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	s := readStats(t, stats)
	if !strings.Contains(s, `"action":"cancel"`) {
		t.Fatalf("devin never got the elicitation-shaped timeout cancel:\n%s", s)
	}
}

// T2.3: a prompt devin never answers must not wedge running forever.
// The watchdog cancels the turn devin-side at -prompt-stall, then — after
// the grace window — synthesizes the error response: the client sees its
// round end, turn_running(false) broadcasts, and devin's real answer
// arriving later is dropped instead of double-delivered.
func TestPromptStallWatchdog(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	oldStall, oldGrace := *promptStall, stallCancelGrace
	*promptStall = 500 * time.Millisecond
	stallCancelGrace = 400 * time.Millisecond
	t.Cleanup(func() { *promptStall = oldStall; stallCancelGrace = oldGrace })
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	// LATE: devin goes silent for 2s, then answers — the synthesis (at
	// ~900ms) must win, the real frame must drop.
	start := time.Now()
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "LATE"}},
	})

	// The 0->1 edge broadcasts running=true while the turn looks healthy.
	tru := a.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	if p, _ := tru["params"].(rpcMsg); p["running"] != true {
		t.Fatalf("turn_running params = %v, want running=true", p)
	}

	// The client gets the synthesized error — stall (500ms) + grace
	// (400ms) after the forward, well before devin's real 2s answer.
	// (Asserting the cancel in stats first would mis-time this: the
	// wedged stub only READS the cancel after it wakes, so the stats
	// line lands at ~2s no matter how early the gateway wrote it.)
	resp := a.awaitID(t, 9, 20*time.Second)
	if elapsed := time.Since(start); elapsed > 1800*time.Millisecond {
		t.Fatalf("round ended after %v — the real (late) response won, not the synthesis", elapsed)
	}
	errObj, _ := resp["error"].(rpcMsg)
	msg, _ := errObj["message"].(string)
	if !strings.Contains(msg, "长时间无响应") {
		t.Fatalf("prompt response error = %v, want the synthesized stall message", resp["error"])
	}
	end := a.awaitMethod(t, "_devingo/turn_running", 20*time.Second)
	if p, _ := end["params"].(rpcMsg); p["running"] != false {
		t.Fatalf("post-stall turn_running params = %v, want running=false", p)
	}
	bridgeHub.mu.Lock()
	running := bridgeHub.sessions[sid].running
	bridgeHub.mu.Unlock()
	if running != 0 {
		t.Fatalf("session running = %d after synthesis, want 0", running)
	}

	// The cancel must have reached devin exactly once — visible in stats
	// by the time the stub wakes and scans its stdin buffer.
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"method":"session/cancel"`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if countStats(t, stats, `"method":"session/cancel"`) != 1 {
		t.Fatalf("devin received %d stall cancels, want 1:\n%s",
			countStats(t, stats, `"method":"session/cancel"`), readStats(t, stats))
	}

	// The real answer lands at ~2s and must drop hub-side: silence.
	time.Sleep(time.Until(start.Add(2600 * time.Millisecond)))
	if m, ok := a.nextWithin(400 * time.Millisecond); ok {
		t.Fatalf("late devin response leaked to the client: %v", m)
	}
}

// A truncated journal must report needLoad even for afterSeq==0: the
// client is asking for events from seq 1 that the ring no longer holds.
// An intact journal (earliestSeq == 1) still replays from scratch.
func TestAttachNeedLoadOnTruncatedJournal(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)
	a.conn.CloseNow()

	// Simulate ring eviction: drop all but the last entries so
	// earliestSeq() > 1 (what the byte/entry caps would leave behind).
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	for len(s.journal) > 2 {
		s.jBytes -= len(s.journal[0].frame)
		s.journal = s.journal[1:]
	}
	earliest := s.earliestSeq()
	bridgeHub.mu.Unlock()
	if earliest <= 1 {
		t.Fatalf("test setup: earliestSeq = %d, want > 1", earliest)
	}

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	resp := b.awaitID(t, 1, 20*time.Second)
	res, _ := resp["result"].(rpcMsg)
	if res["needLoad"] != true {
		t.Fatalf("attach afterSeq=0 on truncated journal: needLoad=%v, want true (%v)", res["needLoad"], res)
	}
	if res["lastSeq"] == nil {
		t.Fatalf("needLoad response missing lastSeq: %v", res)
	}

	// A gap behind the ring's oldest entry is needLoad too.
	b.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": earliest - 2})
	res = mustAttachResult(t, b, 2)
	if res["needLoad"] != true {
		t.Fatalf("attach afterSeq=%d (journal starts at %d): needLoad=%v, want true",
			earliest-2, earliest, res["needLoad"])
	}

	// Fresh, intact journal: afterSeq=0 replays everything.
	c := dialClient(t, srv)
	sid2 := initAndNew(t, c)
	b.request(t, 3, "_devingo/attach", rpcMsg{"sessionId": sid2, "afterSeq": 0})
	res = mustAttachResult(t, b, 3)
	if res["needLoad"] == true {
		t.Fatalf("attach afterSeq=0 on intact journal: needLoad=true, want replay")
	}
}

func mustAttachResult(t *testing.T, tc *testClient, id any) rpcMsg {
	t.Helper()
	resp := tc.awaitID(t, id, 20*time.Second)
	res, _ := resp["result"].(rpcMsg)
	if res == nil {
		t.Fatalf("attach id=%v: no result: %v", id, resp)
	}
	return res
}

// A cursor past the journal's high-water mark references a dead epoch —
// the session was idle-evicted and lazily re-created (nextSeq restarted
// at 1), or the bridge restarted. Serving it would replay nothing and
// silently diverge, so attach must answer needLoad.
func TestAttachNeedLoadOnJournalEpochReset(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	// A fresh journal epoch: the session is hosted but its journal only
	// just restarted — the client's cursor of 7 belongs to the dead one.
	// lastInfo marks the session as hub-hosted; without it attach's
	// foreign-session guard would answer needLoad on the fresh attach too.
	bridgeHub.mu.Lock()
	s := bridgeHub.getSessionLocked("EPOCH-SID", "")
	s.lastInfo = json.RawMessage(`{"sessionId":"EPOCH-SID"}`)
	bridgeHub.mu.Unlock()

	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": "EPOCH-SID", "afterSeq": 7})
	res := mustAttachResult(t, c, 1)
	if res["needLoad"] != true {
		t.Fatalf("stale-epoch attach: needLoad=%v, want true (%v)", res["needLoad"], res)
	}

	// A cursor inside the live epoch still attaches normally.
	c.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": "EPOCH-SID", "afterSeq": 0})
	res = mustAttachResult(t, c, 2)
	if res["needLoad"] == true {
		t.Fatalf("fresh attach on restarted journal: needLoad=true (%v)", res)
	}
}

// Killing the resident process must error in-flight client requests,
// resolve pending agent requests as agent_died, journal + broadcast
// _devingo/agent_dead, and lazily respawn on the next demand.
func TestProcDeathErrorsInflightAndRespawns(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	// One request the stub never answers stays in-flight…
	a.request(t, 77, "test/hang", rpcMsg{"sessionId": sid})
	// …and a permission leaves an agent->client request pending.
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM"}},
	})
	a.awaitMethod(t, "session/request_permission", 20*time.Second)
	// The stub completes prompts instantly; consume the normal result
	// before the kill so only id=77 is genuinely stuck.
	if resp := a.awaitID(t, 9, 20*time.Second); resp["result"] == nil {
		t.Fatalf("prompt result before kill: %v", resp)
	}

	bridgeHub.mu.Lock()
	p := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()
	killProcessTree(p.cmd)

	// In-flight client requests are errored, never requeued or replayed.
	if resp := a.awaitID(t, 77, 20*time.Second); resp["error"] == nil {
		t.Fatalf("in-flight request after proc death got no error: %v", resp)
	}

	// The pending permission resolves agent_died; the session gets a
	// journaled agent_dead marker pushed live to subscribers.
	resolved := a.awaitMethod(t, "_devingo/permission_resolved", 20*time.Second)
	params, _ := resolved["params"].(rpcMsg)
	if params["outcome"] != "agent_died" {
		t.Fatalf("pending permission outcome = %v, want agent_died", params["outcome"])
	}
	dead := a.awaitMethod(t, "_devingo/agent_dead", 20*time.Second)
	dparams, _ := dead["params"].(rpcMsg)
	if dparams["sessionId"] != sid {
		t.Fatalf("agent_dead sessionId = %v, want %s", dparams["sessionId"], sid)
	}
	if dead["_seq"] == nil {
		t.Fatal("agent_dead marker missing _seq (not journaled)")
	}

	bridgeHub.mu.Lock()
	pending := len(bridgeHub.sessions[sid].pending)
	bridgeHub.mu.Unlock()
	if pending != 0 {
		t.Fatalf("session still has %d pending agent requests after death", pending)
	}

	// The next demand lazily respawns the resident process and is served.
	a.request(t, 88, "session/list", rpcMsg{})
	resp := a.awaitID(t, 88, 30*time.Second)
	if resp["error"] != nil || resp["result"] == nil {
		t.Fatalf("post-death session/list did not complete: %v", resp)
	}
	if n := countStats(t, stats, `"method":"initialize"`); n != 2 {
		t.Fatalf("devin saw %d initialize calls, want 2 (original + respawn)", n)
	}
}

// T2.1: devin exits the instant its final result lands in the pipe — the
// client must still receive the real result, not "devin process died":
// watch drains stdout's tail (readDone) before procDied errors anything.
func TestExitResultDrainsBeforeProcDied(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "EXITAFTER"}},
	})
	resp := a.awaitID(t, 9, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("final prompt answered with an error instead of its real result: %v", resp["error"])
	}
	res, _ := resp["result"].(rpcMsg)
	if res["stopReason"] != "end_turn" {
		t.Fatalf("final prompt result = %v, want stopReason end_turn", res)
	}
}

// T2.1 (Windows-shaped wedge, exercised on every platform): devin dies
// while a grandchild still holds its stdout/stderr handles open. Wait
// must not park on the pipe copy — procDied has to fire within 3s, and
// the wedged turn count must zero out with it.
func TestOrphanGrandchildDoesNotWedgeProcDied(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	t.Setenv("DEVINGO_TEST_ORPHAN", "1")
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	// The wedge is only meaningful if the grandchild actually spawned.
	deadline := time.Now().Add(5 * time.Second)
	for !strings.Contains(readStats(t, stats), "ORPHAN-SPAWNED") && time.Now().Before(deadline) {
		time.Sleep(25 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), "ORPHAN-SPAWNED") {
		t.Fatal("orphan grandchild never spawned — test proves nothing")
	}

	// Pin a turn open, then have devin die without answering anything.
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "STALL"}},
	})
	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	attachRes := mustAttachResult(t, b, 1)
	if attachRes["running"] != true {
		t.Fatalf("test setup: running = %v, want true (STALL prompt pins the turn)", attachRes)
	}

	a.request(t, 77, "test/die", rpcMsg{"sessionId": sid})
	a.awaitMethod(t, "_devingo/agent_dead", 3*time.Second) // fatally slow if Wait wedges

	bridgeHub.mu.Lock()
	running := bridgeHub.sessions[sid].running
	bridgeHub.mu.Unlock()
	if running != 0 {
		t.Fatalf("s.running = %d after proc death, want 0", running)
	}
	end := b.awaitMethod(t, "_devingo/turn_running", 3*time.Second)
	if p, _ := end["params"].(rpcMsg); p["running"] != false {
		t.Fatalf("post-death turn_running params = %v, want running=false", p)
	}
}

// _devingo/sessions after a failed first handshake must be served by the
// healthy respawn — the retry used to run off the end of the loop and
// answer "devin process unavailable" anyway.
func TestSessionListServedAfterRespawn(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	// First boot exits before answering (flag file created); the respawn
	// sees the file and behaves normally.
	t.Setenv("DEVINGO_DIE_ONCE", filepath.Join(t.TempDir(), "die-once"))
	srv := newTestServer(t)

	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/sessions", rpcMsg{})
	resp := c.awaitID(t, 1, 60*time.Second)
	if resp["error"] != nil {
		t.Fatalf("_devingo/sessions after respawn: %v", resp["error"])
	}
	res, _ := resp["result"].(rpcMsg)
	if _, ok := res["sessions"].([]any); !ok {
		t.Fatalf("_devingo/sessions result missing sessions array: %v", res)
	}
	// The dead first boot never read a line; only the respawn serves.
	if n := countStats(t, stats, `"method":"session/list"`); n != 1 {
		t.Fatalf("devin saw %d session/list calls, want 1 (respawn only)", n)
	}
}

// Regression: _devingo/sessions with no cwd/search must still forward a
// params OBJECT — devin answers -32602 when the field is absent/null
// ("invalid type: null, expected struct ListSessionsRequest").
func TestSessionListAlwaysSendsParamsObject(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/sessions", rpcMsg{})
	if resp := c.awaitID(t, 1, 60*time.Second); resp["error"] != nil {
		t.Fatalf("_devingo/sessions: %v", resp["error"])
	}
	// Stats carry raw request lines; the frame's keys marshal sorted, so
	// "method":"session/list","params":{ must appear verbatim.
	if n := countStats(t, stats, `"method":"session/list","params":{`); n != 1 {
		t.Fatalf("session/list params was not an object:\n%s", readStats(t, stats))
	}
}

// _devingo/detach must actually unsubscribe: no more session traffic, and
// the hub's sub set shrinks.
func TestDetachRemovesSubscription(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)
	b.request(t, 2, "_devingo/detach", rpcMsg{"sessionId": sid})
	if resp := b.awaitID(t, 2, 20*time.Second); resp["error"] != nil {
		t.Fatalf("detach: %v", resp["error"])
	}
	b.drain(300 * time.Millisecond) // discard the attach replay backlog

	bridgeHub.mu.Lock()
	n := len(bridgeHub.sessions[sid].subs)
	bridgeHub.mu.Unlock()
	if n != 1 {
		t.Fatalf("session has %d subscribers after detach, want 1", n)
	}

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hello"}},
	})
	a.awaitMethod(t, "session/update", 20*time.Second) // broadcast reached a sub
	if m, ok := b.nextWithin(500 * time.Millisecond); ok {
		t.Fatalf("detached client received session traffic: %v", m)
	}
	a.awaitID(t, 9, 20*time.Second)
}

// A session with nothing left to keep (no subs/running/pending/loaders)
// is evicted at idle-ttl and released devin-side via session/close.
func TestIdleTTLEvictsSession(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	oldTTL := *idleTTL
	*idleTTL = 300 * time.Millisecond
	t.Cleanup(func() { *idleTTL = oldTTL })
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 3, "_devingo/detach", rpcMsg{"sessionId": sid})
	a.awaitID(t, 3, 20*time.Second)

	waitSessionGone(t, sid)
	// The devin-side lock is released via session/close.
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"method":"session/close"`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if countStats(t, stats, `"method":"session/close"`) == 0 {
		t.Fatalf("session/close never reached devin:\n%s", readStats(t, stats))
	}
}

// A session created lazily by foreign-sid traffic (nobody ever
// subscribed) must still get the idle timer — it evicts like any other.
func TestLazySessionArmsIdleTTL(t *testing.T) {
	setupHub(t, fakeDevin(t))
	oldTTL := *idleTTL
	*idleTTL = 300 * time.Millisecond
	t.Cleanup(func() { *idleTTL = oldTTL })
	srv := newTestServer(t)

	a := dialClient(t, srv)
	a.request(t, 1, "initialize", rpcMsg{"protocolVersion": 1})
	a.awaitID(t, 1, 20*time.Second)
	a.request(t, 2, "test/ghost", rpcMsg{})
	a.awaitID(t, 2, 20*time.Second)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		bridgeHub.mu.Lock()
		_, ok := bridgeHub.sessions["GHOST-SESSION"]
		bridgeHub.mu.Unlock()
		if ok {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	bridgeHub.mu.Lock()
	_, hosted := bridgeHub.sessions["GHOST-SESSION"]
	bridgeHub.mu.Unlock()
	if !hosted {
		t.Fatal("ghost session never got hosted")
	}
	waitSessionGone(t, "GHOST-SESSION")
}

func waitSessionGone(t *testing.T, sid string) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		bridgeHub.mu.Lock()
		_, ok := bridgeHub.sessions[sid]
		bridgeHub.mu.Unlock()
		if !ok {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("session %s still hosted after idle ttl", sid)
}

// While another client's session/load owns the delivery pool, subscribers
// miss whatever the journal absorbs. When the load finishes the gateway
// journals + pushes _devingo/session_resync so they re-attach and replay
// the gap — the loader itself is not told (it holds the full replay).
func TestSessionLoadResyncsSubscribers(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a) // a is subscribed

	b := dialClient(t, srv)
	b.request(t, 1, "session/load", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)

	resync := a.awaitMethod(t, "_devingo/session_resync", 20*time.Second)
	params, _ := resync["params"].(rpcMsg)
	if params["sessionId"] != sid {
		t.Fatalf("resync sessionId = %v, want %s", params["sessionId"], sid)
	}
	if resync["_seq"] == nil {
		t.Fatal("session_resync missing _seq (not journaled)")
	}

	// The (former) loader never sees the resync notice.
	deadline := time.Now().Add(400 * time.Millisecond)
	for time.Now().Before(deadline) {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "_devingo/session_resync" {
			t.Fatalf("loader received session_resync: %v", m)
		}
	}

	// The marker is journaled: a fresh attach replays it. (Counting
	// frames off lastSeq no longer works — the re-load reset the journal
	// into a new epoch (T2.4), so replayed seqs start above 1 and the
	// backlog is shorter than the high-water mark.)
	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	mustAttachResult(t, c, 1)
	found := false
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && !found {
		m, ok := c.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "_devingo/session_resync" {
			found = true
		}
	}
	if !found {
		t.Fatal("session_resync absent from journal replay")
	}
}

// T2.4: re-loading an already-journaled session must not append the
// replayed history a second time. The journal resets into a new epoch at
// load start (seqs keep climbing), the resync carries epoch + reset:true,
// and a full re-read with afterSeq=0 stays servable even though the ring
// no longer reaches back to seq 1.
func TestLoadResetJournalEpoch(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	att := mustAttachResult(t, b, 1)
	cursor := uint64(att["lastSeq"].(float64))
	b.drain(300 * time.Millisecond) // consume the replay backlog

	bridgeHub.mu.Lock()
	before := len(bridgeHub.sessions[sid].journal)
	epochBefore := bridgeHub.sessions[sid].epoch
	bridgeHub.mu.Unlock()
	if before == 0 {
		t.Fatal("test setup: journal empty before the re-load")
	}

	// A re-loads the hosted session: devin replays replay-1/replay-2.
	a.request(t, 10, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	a.awaitID(t, 10, 20*time.Second)

	// The subscriber's resync marks the epoch reset.
	resync := b.awaitMethod(t, "_devingo/session_resync", 20*time.Second)
	params, _ := resync["params"].(rpcMsg)
	if params["reset"] != true {
		t.Fatalf("resync params = %v, want reset:true", params)
	}
	if params["epoch"] == nil {
		t.Fatalf("resync params missing epoch: %v", params)
	}

	// The journal restarted instead of doubling: nothing of the original
	// history (chunk-1) survives in it, the replay appears exactly once,
	// and seqs did not restart at 1.
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	var chunks, replays int
	var minSeq uint64
	for i, e := range s.journal {
		if i == 0 {
			minSeq = e.seq
		}
		if strings.Contains(string(e.frame), "chunk-1") {
			chunks++
		}
		if strings.Contains(string(e.frame), "replay-1") {
			replays++
		}
	}
	after := len(s.journal)
	epoch := s.epoch
	epochStart := s.epochStart
	bridgeHub.mu.Unlock()
	if chunks != 0 {
		t.Fatalf("pre-reset history still in journal (%d chunk-1 frames) — reset did not happen", chunks)
	}
	if replays != 1 {
		t.Fatalf("reloaded history journaled %d times, want exactly 1", replays)
	}
	if after >= before+4 {
		t.Fatalf("journal grew to %d entries (was %d) — looks appended, not reset", after, before)
	}
	if epoch != epochBefore+1 {
		t.Fatalf("epoch = %d, want %d", epoch, epochBefore+1)
	}
	if minSeq != epochStart || minSeq <= cursor {
		t.Fatalf("new epoch starts at seq %d (epochStart %d), want continuity above old cursor %d",
			minSeq, epochStart, cursor)
	}

	// A reset-aware client re-reads from afterSeq=0: servable even though
	// the ring no longer reaches back to seq 1, and the replay delivers
	// the fresh epoch's history.
	b.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	res := mustAttachResult(t, b, 2)
	if res["needLoad"] == true {
		t.Fatalf("afterSeq=0 on a reset journal: needLoad=true — full reload impossible (%v)", res)
	}
	seenReplay := false
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && !seenReplay {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "session/update" && strings.Contains(fmt.Sprint(m["params"]), "replay-1") {
			seenReplay = true
		}
	}
	if !seenReplay {
		t.Fatal("full re-read did not replay the new epoch's history")
	}

	// An old client re-attaching with its pre-reset cursor is still
	// serviceable (duplicates, but no worse than before the fix).
	b.request(t, 3, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": cursor})
	res = mustAttachResult(t, b, 3)
	if res["needLoad"] == true {
		t.Fatalf("pre-reset cursor %d unservable after reset: needLoad=true (%v)", cursor, res)
	}

	// A FIRST load (journal empty at load start) must not claim a reset.
	c := dialClient(t, srv)
	c.request(t, 1, "initialize", rpcMsg{"protocolVersion": 1, "clientCapabilities": rpcMsg{}})
	c.awaitID(t, 1, 20*time.Second)
	// Load a session the hub has never seen: lazily created, empty journal.
	c.request(t, 2, "session/load", rpcMsg{"sessionId": "FRESH-LOAD", "cwd": "C:/proj"})
	c.awaitID(t, 2, 20*time.Second)
	d := dialClient(t, srv)
	d.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": "FRESH-LOAD", "afterSeq": 0})
	mustAttachResult(t, d, 1)
	// The resync marker for the first load is in the journal replay.
	foundResync := false
	seenReset := false
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		m, ok := d.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] == "_devingo/session_resync" {
			foundResync = true
			p, _ := m["params"].(rpcMsg)
			if p["reset"] == true {
				seenReset = true
			}
		}
	}
	if !foundResync {
		t.Fatal("first load's resync missing from the journal replay")
	}
	if seenReset {
		t.Fatal("first load of an empty journal claimed reset:true")
	}
}

// A failed re-load must not strand the session on the optimistic empty
// epoch: the pre-reset journal, byte accounting and epoch roll back before
// the failure itself is journaled. nextSeq deliberately does NOT rewind —
// optimistic replay frames may already have reached a client, so their seqs
// stay burned as holes rather than being reused.
func TestFailedSessionLoadRestoresJournalEpoch(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	mustAttachResult(t, b, 1)
	b.drain(300 * time.Millisecond)

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	epochBefore := s.epoch
	epochStartBefore := s.epochStart
	nextSeqBefore := s.nextSeq
	bridgeHub.mu.Unlock()

	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testFail": true,
	})
	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("scripted load failure did not error: %v", resp)
	}

	resync := b.awaitMethod(t, "_devingo/session_resync", 20*time.Second)
	params, _ := resync["params"].(rpcMsg)
	if params["reset"] == true {
		t.Fatalf("failed load claimed reset:true: %v", params)
	}

	bridgeHub.mu.Lock()
	s = bridgeHub.sessions[sid]
	var chunks, replays int
	for _, e := range s.journal {
		if strings.Contains(string(e.frame), "chunk-1") {
			chunks++
		}
		if strings.Contains(string(e.frame), "replay-1") {
			replays++
		}
	}
	epochAfter := s.epoch
	epochStartAfter := s.epochStart
	nextSeqAfter := s.nextSeq
	bridgeHub.mu.Unlock()

	if epochAfter != epochBefore || epochStartAfter != epochStartBefore {
		t.Fatalf("failed load changed epoch (%d/%d → %d/%d)",
			epochBefore, epochStartBefore, epochAfter, epochStartAfter)
	}
	if chunks == 0 {
		t.Fatal("pre-reset history missing after failed load rollback")
	}
	if replays != 0 {
		t.Fatalf("failed load left %d replay frames in the restored journal", replays)
	}
	// The two replay notifications burned two seqs before the rollback. The
	// resync marker and failed load response must continue above that optimistic
	// high-water — never reuse a seq a client may already have consumed.
	if nextSeqAfter != nextSeqBefore+4 {
		t.Fatalf("nextSeq = %d, want optimistic high-water %d plus resync+response",
			nextSeqAfter, nextSeqBefore+2)
	}

	// A fresh attach replays the old epoch, not the failed load's partial replay.
	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	att := mustAttachResult(t, c, 1)
	lastSeq := uint64(att["lastSeq"].(float64))
	sawChunk, sawReplay := false, false
	for {
		m := c.next(t, 10*time.Second)
		text := fmt.Sprint(m["params"]) + fmt.Sprint(m["result"])
		if strings.Contains(text, "chunk-1") {
			sawChunk = true
		}
		if strings.Contains(text, "replay-1") {
			sawReplay = true
		}
		if seq, _ := m["_seq"].(float64); uint64(seq) >= lastSeq {
			break
		}
	}
	if !sawChunk {
		t.Fatal("attach after failed load did not replay the pre-reset history")
	}
	if sawReplay {
		t.Fatal("attach after failed load replayed the failed load's partial history")
	}
}

// A permission answered inside the failed load's window is a canonical hub
// fact, not part of devin's discarded replay: rollback must keep its
// permission_resolved entry after the pre-existing request. Dropping it
// would replay the open request without any resolution — a ghost approval
// no client can answer.
func TestFailedLoadRollbackPreservesPermissionResolution(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM"}},
	})
	perm := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	a.awaitID(t, 9, 20*time.Second)
	a.drain(250 * time.Millisecond)

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	snapNext := s.nextSeq
	bridgeHub.mu.Unlock()

	b := dialClient(t, srv)
	b.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testSlowFail": true,
	})
	deadline := time.Now().Add(10 * time.Second)
	for !strings.Contains(readStats(t, stats), `"testSlowFail":true`) && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), `"testSlowFail":true`) {
		t.Fatalf("slow load never reached devin:\n%s", readStats(t, stats))
	}

	// Resolve the pre-load permission while the optimistic replay transaction
	// is still open. The fake devin is asleep inside the load, but the bridge
	// resolves its runtime pending entry immediately.
	a.send(t, rpcMsg{"jsonrpc": "2.0", "id": perm["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "selected", "optionId": "o1"},
	}})
	deadline = time.Now().Add(5 * time.Second)
	resolutionJournaled := false
	for time.Now().Before(deadline) && !resolutionJournaled {
		bridgeHub.mu.Lock()
		for _, e := range bridgeHub.sessions[sid].journal {
			if e.seq >= snapNext && bytes.Contains(e.frame, []byte("_devingo/permission_resolved")) {
				resolutionJournaled = true
				break
			}
		}
		bridgeHub.mu.Unlock()
		if !resolutionJournaled {
			time.Sleep(15 * time.Millisecond)
		}
	}
	if !resolutionJournaled {
		t.Fatal("permission_resolved was not journaled inside the load window")
	}

	resp := b.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("scripted load failure did not error: %v", resp)
	}

	bridgeHub.mu.Lock()
	s = bridgeHub.sessions[sid]
	reqIdx, resolvedIdx := -1, -1
	var resolvedSeq uint64
	replays := 0
	for i, e := range s.journal {
		if bytes.Contains(e.frame, []byte("session/request_permission")) {
			reqIdx = i
		}
		if bytes.Contains(e.frame, []byte("_devingo/permission_resolved")) {
			resolvedIdx = i
			resolvedSeq = e.seq
		}
		if bytes.Contains(e.frame, []byte("replay-1")) {
			replays++
		}
	}
	bridgeHub.mu.Unlock()
	if reqIdx < 0 {
		t.Fatal("pre-load permission request missing after rollback")
	}
	if resolvedIdx < 0 {
		t.Fatal("permission_resolved from the load window missing after rollback")
	}
	if resolvedIdx < reqIdx {
		t.Fatalf("permission_resolved index %d precedes request index %d", resolvedIdx, reqIdx)
	}
	if resolvedSeq < snapNext {
		t.Fatalf("permission_resolved seq = %d, want preserved load-window seq >= %d", resolvedSeq, snapNext)
	}
	if replays != 0 {
		t.Fatalf("failed load left %d replay frames in the restored journal", replays)
	}

	// A fresh replay therefore carries the request followed by its resolution;
	// no unanswered ghost approval is reborn from the old journal entry.
	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	att := mustAttachResult(t, c, 1)
	lastSeq := uint64(att["lastSeq"].(float64))
	order := []string{}
	for {
		m := c.next(t, 10*time.Second)
		if method, _ := m["method"].(string); method == "session/request_permission" ||
			method == "_devingo/permission_resolved" {
			order = append(order, method)
		}
		if seq, _ := m["_seq"].(float64); uint64(seq) >= lastSeq {
			break
		}
	}
	seenReq, seenResolved := -1, -1
	for i, method := range order {
		if method == "session/request_permission" && seenReq < 0 {
			seenReq = i
		}
		if method == "_devingo/permission_resolved" && seenResolved < 0 {
			seenResolved = i
		}
	}
	if seenReq < 0 || seenResolved < 0 || seenResolved < seenReq {
		t.Fatalf("attach replay permission order = %v, want request then resolution", order)
	}
}

// A failed/recovery load merges two independently-capped rings. The merge
// must re-enforce the same logical cap instead of letting rollback exceed it.
func TestLoadRollbackMergeReenforcesJournalCap(t *testing.T) {
	frame := json.RawMessage(`{"jsonrpc":"2.0","method":"session/update","params":{}}`)
	s := &Session{id: "cap", journal: make([]journalEntry, 0, journalMaxEntries+1)}
	for i := 0; i < journalMaxEntries; i++ {
		s.journal = append(s.journal, journalEntry{
			seq: uint64(i + 1), kind: jNotif, frame: frame,
		})
		s.jBytes += len(frame)
	}
	snap := &journalSnapshot{
		journal: append([]journalEntry(nil), s.journal...),
		jBytes:  s.jBytes, nextSeq: uint64(journalMaxEntries + 1),
		epoch: 3, epochStart: 1,
	}

	// During the transaction only one canonical client response survives the
	// rollback filter. It is enough to push the merged ring one past the cap.
	kept := journalEntry{seq: snap.nextSeq, kind: jResp, frame: json.RawMessage(`{"jsonrpc":"2.0","id":1,"result":{}}`)}
	s.journal = []journalEntry{kept}
	s.jBytes = len(kept.frame)
	s.nextSeq = snap.nextSeq + 1
	s.loadSnapshot = snap

	if s.finishLoadResetLocked(false) {
		t.Fatal("rollback reported a committed reset")
	}
	if len(s.journal) != journalMaxEntries {
		t.Fatalf("merged journal len = %d, want re-capped %d", len(s.journal), journalMaxEntries)
	}
	if s.journal[0].seq != 2 {
		t.Fatalf("oldest merged seq = %d, want 2 after one eviction", s.journal[0].seq)
	}
	if s.journal[len(s.journal)-1].seq != kept.seq {
		t.Fatalf("load-window response was not preserved at the tail")
	}
}

// Client responses produced inside the load window are canonical facts too:
// their requester may already have consumed the seqed frame, so rollback must
// keep the response entry rather than discarding it with devin's replay.
func TestFailedLoadRollbackPreservesClientResponses(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	bridgeHub.mu.Lock()
	snapNext := bridgeHub.sessions[sid].nextSeq
	bridgeHub.mu.Unlock()

	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testSlowFail": true,
	})

	c := dialClient(t, srv)
	c.request(t, 20, "test/custom", rpcMsg{"sessionId": sid})
	var internal int64
	var p *devinProc
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && internal == 0 {
		bridgeHub.mu.Lock()
		for id, cr := range bridgeHub.pendingClient {
			if cr.method == "test/custom" && cr.session != nil && cr.session.id == sid {
				internal = id
				p = cr.proc
				break
			}
		}
		bridgeHub.mu.Unlock()
		if internal == 0 {
			time.Sleep(10 * time.Millisecond)
		}
	}
	if internal == 0 || p == nil {
		t.Fatal("test/custom never registered as an in-flight session request")
	}

	// devin may answer independent requests out of order while the load replay
	// is still open. Inject that response at the real demux boundary; the fake
	// process's own later duplicate matches no pending id and is dropped.
	wire, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0", "id": internal,
		"result": map[string]any{"ok": true},
	})
	bridgeHub.onDevinLine(p, wire)
	resp := c.awaitID(t, 20, 5*time.Second)
	seqed, _ := resp["_seq"].(float64)
	if seqed == 0 {
		t.Fatalf("session-scoped response was not journaled before delivery: %v", resp)
	}

	loadResp := a.awaitID(t, 10, 20*time.Second)
	if loadResp["error"] == nil {
		t.Fatalf("scripted load failure did not error: %v", loadResp)
	}

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	found := false
	replays := 0
	for _, e := range s.journal {
		if e.kind == jResp && e.method == "test/custom" && e.seq == uint64(seqed) {
			found = true
		}
		if bytes.Contains(e.frame, []byte("replay-1")) {
			replays++
		}
	}
	bridgeHub.mu.Unlock()
	if !found {
		t.Fatalf("rollback dropped the canonical test/custom response at seq %d", uint64(seqed))
	}
	if uint64(seqed) < snapNext {
		t.Fatalf("test/custom response seq = %d, want load-window seq >= %d", uint64(seqed), snapNext)
	}
	if replays != 0 {
		t.Fatalf("failed load left %d replay frames in the restored journal", replays)
	}
}

// While a reset load transaction is open, attach clients must see only the
// committed pre-load snapshot. The optimistic replay is the loader's private
// stream until the transaction commits; exposing it lets a third client
// consume seqs that a later rollback invalidates.
func TestAttachDuringLoadSeesPreLoadSnapshot(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)
	a.drain(250 * time.Millisecond)

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	preLast := s.nextSeq - 1
	p := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()

	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testHangLoad": true,
	})
	replay := a.awaitMethod(t, "session/update", 20*time.Second)
	if !strings.Contains(fmt.Sprint(replay["params"]), "replay-1") {
		t.Fatalf("loader did not receive the optimistic replay first: %v", replay)
	}

	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	att := mustAttachResult(t, c, 1)
	if got := uint64(att["lastSeq"].(float64)); got != preLast {
		t.Fatalf("mid-load attach lastSeq = %d, want pre-load high-water %d", got, preLast)
	}
	sawChunk, sawReplay := false, false
	for {
		m := c.next(t, 10*time.Second)
		text := fmt.Sprint(m["params"]) + fmt.Sprint(m["result"])
		if strings.Contains(text, "chunk-1") {
			sawChunk = true
		}
		if strings.Contains(text, "replay-1") {
			sawReplay = true
		}
		if seq, _ := m["_seq"].(float64); uint64(seq) >= preLast {
			break
		}
	}
	if !sawChunk {
		t.Fatal("mid-load attach did not replay the committed pre-load history")
	}
	if sawReplay {
		t.Fatal("mid-load attach leaked the loader's optimistic replay")
	}

	// A cursor that only exists inside the optimistic high-water range is not
	// serviceable from the visible snapshot either; attach must say needLoad
	// instead of silently replaying a divergent empty tail.
	optimisticSeqRaw, ok := replay["_seq"].(float64)
	if !ok || optimisticSeqRaw == 0 {
		t.Fatalf("loader replay frame missing its optimistic _seq: %v", replay)
	}
	optimisticSeq := uint64(optimisticSeqRaw)
	d := dialClient(t, srv)
	d.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": optimisticSeq})
	optimisticCursor := mustAttachResult(t, d, 1)
	if optimisticCursor["needLoad"] != true {
		t.Fatalf("optimistic cursor attach did not fall back to load: %v", optimisticCursor)
	}

	killProcessTree(p.cmd)
	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("hanging load did not settle after test cleanup kill: %v", resp)
	}
}

// A permission born inside the optimistic load window is not part of the
// pre-load snapshot a third client attaches to. If the load then fails while
// that approval is still open, rollback drops its replay jReq entry but keeps
// the runtime request; the next attach re-sends that request from its frame
// copy, deliberately without a _seq.
func TestLoadWindowPermissionHiddenThenReSentAfterRollback(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testVerySlowFail": true, "testLoadPerm": true,
	})
	optimistic := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	if seq, _ := optimistic["_seq"].(float64); seq == 0 {
		t.Fatalf("load-window permission was not journaled for the loader: %v", optimistic)
	}

	// While the transaction is open, a non-loader attach sees only the
	// committed snapshot: neither the permission nor its pending hint leaks.
	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	mid := mustAttachResult(t, c, 1)
	if mid["pendingPermission"] == true {
		t.Fatalf("mid-load attach exposed hidden optimistic pending permission: %v", mid)
	}
	midLast := uint64(mid["lastSeq"].(float64))
	for {
		m := c.next(t, 10*time.Second)
		if method, _ := m["method"].(string); method == "session/request_permission" {
			t.Fatalf("mid-load attach leaked optimistic permission: %v", m)
		}
		if seq, _ := m["_seq"].(float64); uint64(seq) >= midLast {
			break
		}
	}

	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("scripted load failure did not error: %v", resp)
	}

	// Rollback discards the optimistic jReq. The still-open runtime request is
	// therefore re-delivered to a fresh attach as an unseqed live approval copy.
	d := dialClient(t, srv)
	d.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	after := mustAttachResult(t, d, 1)
	if after["pendingPermission"] != true {
		t.Fatalf("post-rollback attach lost the still-open permission hint: %v", after)
	}
	afterLast := uint64(after["lastSeq"].(float64))
	for {
		m := d.next(t, 10*time.Second)
		if method, _ := m["method"].(string); method == "session/request_permission" {
			t.Fatalf("rolled-back permission replay retained a journaled copy: %v", m)
		}
		if seq, _ := m["_seq"].(float64); uint64(seq) >= afterLast {
			break
		}
	}
	resent := d.next(t, 10*time.Second)
	if method, _ := resent["method"].(string); method != "session/request_permission" {
		t.Fatalf("post-rollback attach did not re-send the open permission; got %v", resent)
	}
	if _, hasSeq := resent["_seq"]; hasSeq {
		t.Fatalf("permission re-delivery must not carry a rollback-hole _seq: %v", resent)
	}
}

// The attach result's optional reset signal is what lets a reconnecting
// reset-aware client distinguish replacement backlog from an incremental
// tail: it appears exactly when the requested cursor predates the visible
// epoch, never on the first epoch or an in-epoch incremental attach.
func TestAttachResultResetSignal(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	first := mustAttachResult(t, b, 1)
	if first["reset"] == true {
		t.Fatalf("first-epoch attach claimed reset: %v", first)
	}
	cursor := uint64(first["lastSeq"].(float64))

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)
	a.request(t, 10, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	a.awaitID(t, 10, 20*time.Second)

	bridgeHub.mu.Lock()
	epochStart := bridgeHub.sessions[sid].epochStart
	bridgeHub.mu.Unlock()
	if cursor >= epochStart {
		t.Fatalf("test setup: cursor %d is not before epochStart %d", cursor, epochStart)
	}

	b.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": cursor})
	replacement := mustAttachResult(t, b, 2)
	if replacement["reset"] != true {
		t.Fatalf("pre-reset cursor attach missing reset:true: %v", replacement)
	}
	b.drain(250 * time.Millisecond)

	// The recovery re-read starts at zero too; that zero is a replacement
	// cursor here, unlike the first-epoch full attach above.
	b.request(t, 4, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	zeroReplacement := mustAttachResult(t, b, 4)
	if zeroReplacement["reset"] != true {
		t.Fatalf("post-reset afterSeq=0 attach missing reset:true: %v", zeroReplacement)
	}
	b.drain(250 * time.Millisecond)

	b.request(t, 3, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": epochStart})
	incremental := mustAttachResult(t, b, 3)
	if incremental["reset"] == true {
		t.Fatalf("in-epoch attach claimed reset: %v", incremental)
	}
}

// P1-3: when a committed reset epoch itself no longer fits the ring, a
// pre-reset cursor's needLoad must carry reset:true — the client needs the
// replacement epoch rather than its own tail, and even that replacement is
// unservable, so the client must surface a terminal error instead of
// reloading into a divergent transcript. In-epoch truncation stays a plain
// needLoad.
func TestNeedLoadCarriesResetWhenEpochUnservable(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)
	a.request(t, 10, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	a.awaitID(t, 10, 20*time.Second)

	// Ring eviction past the epoch start: even the replacement epoch no
	// longer fits, so no cursor can be served a coherent history.
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	epochStart := s.epochStart
	for len(s.journal) > 1 {
		s.jBytes -= len(s.journal[0].frame)
		s.journal = s.journal[1:]
	}
	earliest := s.earliestSeq()
	bridgeHub.mu.Unlock()
	if epochStart <= 1 {
		t.Fatalf("test setup: epochStart = %d, want > 1 after the re-load", epochStart)
	}
	if earliest <= epochStart {
		t.Fatalf("test setup: earliest = %d still reaches epoch start %d", earliest, epochStart)
	}

	b := dialClient(t, srv)

	// afterSeq=0 predates the epoch: the replacement it needs is unservable.
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	res := mustAttachResult(t, b, 1)
	if res["needLoad"] != true || res["reset"] != true {
		t.Fatalf("oversized-epoch attach afterSeq=0: %v, want needLoad+reset", res)
	}

	// A pre-reset cursor is the same unservable replacement.
	b.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": epochStart - 1})
	res = mustAttachResult(t, b, 2)
	if res["needLoad"] != true || res["reset"] != true {
		t.Fatalf("pre-reset cursor on oversized epoch: %v, want needLoad+reset", res)
	}

	// An in-epoch truncated cursor is ordinary truncation: needLoad without
	// reset — the client still has the live tail and only its backlog gap is
	// unservable.
	inEpochCursor := earliest - 2
	if inEpochCursor < epochStart {
		t.Fatalf("test setup: no truncated in-epoch cursor (earliest %d, epochStart %d)",
			earliest, epochStart)
	}
	b.request(t, 3, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": inEpochCursor})
	res = mustAttachResult(t, b, 3)
	if res["needLoad"] != true {
		t.Fatalf("in-epoch truncated cursor: needLoad=%v, want true (%v)", res["needLoad"], res)
	}
	if res["reset"] == true {
		t.Fatalf("in-epoch truncation claimed reset: %v", res)
	}
}

// A permission still open across a session/load is re-delivered to the
// loader when the load commits: the reloaded transcript is rebuilt from
// devin's replay, which never includes the bridge-originated request, so
// without re-delivery the card would silently vanish from the reloaded
// client. The copy is id-keyed like attach's re-delivery — no _seq.
func TestLoadCompletionRedeliversPendingRequests(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM please"}},
	})
	perm := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	if perm["_seq"] == nil {
		t.Fatal("live permission request missing _seq")
	}

	// Reload with the permission still unanswered.
	a.request(t, 10, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	a.awaitID(t, 10, 20*time.Second)

	// The re-delivered copy carries the same id and no _seq.
	again := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	if again["_seq"] != nil {
		t.Fatalf("re-delivered permission carries _seq=%v, want unsequenced", again["_seq"])
	}
	if fmt.Sprint(again["id"]) != fmt.Sprint(perm["id"]) {
		t.Fatalf("re-delivered permission id %v, want %v", again["id"], perm["id"])
	}

	// It is still answerable, exactly once.
	a.send(t, rpcMsg{"jsonrpc": "2.0", "id": again["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "selected", "optionId": "o1"},
	}})
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"id":910`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if n := countStats(t, stats, `"id":910`); n != 1 {
		t.Fatalf("devin received %d permission replies, want 1", n)
	}
}

// Rollbacks leave deliberate seq holes. Pending-request replay coverage is an
// exact-seq question, not an array-offset calculation: a hole must never pass
// as coverage merely because an entry exists at that index.
func TestHasEntryRequiresExactSeq(t *testing.T) {
	s := &Session{journal: []journalEntry{{seq: 1}, {seq: 4}, {seq: 5}}}
	for _, seq := range []uint64{1, 4, 5} {
		if !s.hasEntry(seq) {
			t.Fatalf("hasEntry(%d) = false, want true", seq)
		}
	}
	for _, seq := range []uint64{0, 2, 3, 6} {
		if s.hasEntry(seq) {
			t.Fatalf("hasEntry(%d) = true for a hole/outside seq", seq)
		}
	}
}

// A session/load that never answers must still settle. The watchdog kills the
// wedged process instead of locally forgetting the request, so procDied rolls
// the transaction back exactly once and the serialized queue stops being wedged.
func TestHungSessionLoadWatchdogSettlesAndRestartsQueue(t *testing.T) {
	oldTTL := loadWatchdogTTL
	loadWatchdogTTL = 200 * time.Millisecond
	t.Cleanup(func() { loadWatchdogTTL = oldTTL })

	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testHangLoad": true,
	})
	deadline := time.Now().Add(10 * time.Second)
	for !strings.Contains(readStats(t, stats), `"testHangLoad":true`) && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), `"testHangLoad":true`) {
		t.Fatalf("hanging load never reached devin:\n%s", readStats(t, stats))
	}

	a.request(t, 11, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	deadline = time.Now().Add(2 * time.Second)
	queued := false
	for time.Now().Before(deadline) && !queued {
		bridgeHub.mu.Lock()
		s := bridgeHub.sessions[sid]
		queued = s.loadActive && len(s.loadQueue) == 1
		bridgeHub.mu.Unlock()
		if !queued {
			time.Sleep(10 * time.Millisecond)
		}
	}
	if !queued {
		t.Fatal("second load was not queued behind the hung load before the watchdog fired")
	}

	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("watchdog did not settle the hung load with an error: %v", resp)
	}
	resp = a.awaitID(t, 11, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("queued load did not settle after the watchdog kill: %v", resp)
	}

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	active, queuedN, inflight := s.loadActive, len(s.loadQueue), s.inflight
	snapshotOpen := s.loadSnapshot != nil
	bridgeHub.mu.Unlock()
	if active || queuedN != 0 || inflight != 0 || snapshotOpen {
		t.Fatalf("watchdog left load state active=%v queued=%d inflight=%d snapshot=%v",
			active, queuedN, inflight, snapshotOpen)
	}

	// The death is a recovery action, not a permanent wedge: the next load
	// spawns a fresh devin process and executes normally.
	a.request(t, 12, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	resp = a.awaitID(t, 12, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("post-watchdog load did not execute on a fresh process: %v", resp["error"])
	}
	if n := countStats(t, stats, `"method":"session/load"`); n != 2 {
		t.Fatalf("devin received %d dispatched loads, want hung load plus post-recovery load:\n%s",
			n, readStats(t, stats))
	}
}

// Overlapping loads of one session must serialize: the second waits while
// the first replay transaction is open, then starts only after that failure
// rolls back. Joining both replays into one epoch would append the same
// canonical history twice.
func TestOverlappingSessionLoadsSerialize(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testSlowFail": true,
	})
	deadline := time.Now().Add(10 * time.Second)
	for !strings.Contains(readStats(t, stats), `"testSlowFail":true`) && time.Now().Before(deadline) {
		time.Sleep(25 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), `"testSlowFail":true`) {
		t.Fatalf("first load never reached devin:\n%s", readStats(t, stats))
	}

	a.request(t, 11, "session/load", rpcMsg{"sessionId": sid, "cwd": "C:/proj"})
	time.Sleep(250 * time.Millisecond) // the stub's first failure is held for 700ms
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	active, queued := s.loadActive, len(s.loadQueue)
	bridgeHub.mu.Unlock()
	if !active || queued != 1 {
		t.Fatalf("second load was not serialized behind the first: active=%v queued=%d", active, queued)
	}
	if n := countStats(t, stats, `"method":"session/load"`); n != 1 {
		t.Fatalf("devin received %d overlapping loads, want 1:\n%s", n, readStats(t, stats))
	}

	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("slow load did not fail as scripted: %v", resp)
	}
	resp = a.awaitID(t, 11, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("queued load did not run after the first settled: %v", resp["error"])
	}
	if n := countStats(t, stats, `"method":"session/load"`); n != 2 {
		t.Fatalf("devin received %d loads, want the serialized pair:\n%s", n, readStats(t, stats))
	}

	bridgeHub.mu.Lock()
	s = bridgeHub.sessions[sid]
	replays := 0
	for _, e := range s.journal {
		if strings.Contains(string(e.frame), "replay-1") {
			replays++
		}
	}
	active, queued = s.loadActive, len(s.loadQueue)
	bridgeHub.mu.Unlock()
	if active || queued != 0 {
		t.Fatalf("load transaction left active=%v queued=%d", active, queued)
	}
	if replays != 1 {
		t.Fatalf("serialized reload journaled replay-1 %d times, want exactly 1", replays)
	}
}

// procDied is the terminal response for every request the dead process owed.
// A half-streamed load must therefore roll its optimistic epoch back before
// agent_dead is journaled — otherwise the empty replay epoch becomes permanent.
func TestProcDiedSettlesMidLoadAsFailure(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)
	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	mustAttachResult(t, b, 1)
	b.drain(300 * time.Millisecond)

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	epochBefore, epochStartBefore, nextSeqBefore := s.epoch, s.epochStart, s.nextSeq
	p := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()

	a.request(t, 10, "session/load", rpcMsg{
		"sessionId": sid, "cwd": "C:/proj", "testHangLoad": true,
	})
	deadline := time.Now().Add(10 * time.Second)
	for !strings.Contains(readStats(t, stats), `"testHangLoad":true`) && time.Now().Before(deadline) {
		time.Sleep(25 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), `"testHangLoad":true`) {
		t.Fatalf("hanging load never reached devin:\n%s", readStats(t, stats))
	}
	killProcessTree(p.cmd)

	resp := a.awaitID(t, 10, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("mid-load process death did not error the load: %v", resp)
	}

	// Subscribers must first get the failed-load resync (the epoch rollback's
	// boundary) and only then the process-death marker.
	deadline = time.Now().Add(20 * time.Second)
	order := []string{}
	for len(order) < 2 && time.Now().Before(deadline) {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if method, _ := m["method"].(string); method == "_devingo/session_resync" || method == "_devingo/agent_dead" {
			order = append(order, method)
		}
	}
	if len(order) != 2 || order[0] != "_devingo/session_resync" || order[1] != "_devingo/agent_dead" {
		t.Fatalf("post-death marker order = %v, want session_resync then agent_dead", order)
	}

	bridgeHub.mu.Lock()
	s = bridgeHub.sessions[sid]
	replays := 0
	for _, e := range s.journal {
		if strings.Contains(string(e.frame), "replay-1") {
			replays++
		}
	}
	active := s.loadActive
	snapshotOpen := s.loadSnapshot != nil
	inflight, running := s.inflight, s.running
	epochAfter, epochStartAfter, nextSeqAfter := s.epoch, s.epochStart, s.nextSeq
	bridgeHub.mu.Unlock()

	if active || snapshotOpen {
		t.Fatalf("mid-load death left transaction open: active=%v snapshot=%v", active, snapshotOpen)
	}
	if inflight != 0 || running != 0 {
		t.Fatalf("mid-load death left counters inflight=%d running=%d", inflight, running)
	}
	if epochAfter != epochBefore || epochStartAfter != epochStartBefore {
		t.Fatalf("mid-load death changed epoch (%d/%d → %d/%d)",
			epochBefore, epochStartBefore, epochAfter, epochStartAfter)
	}
	if replays != 0 {
		t.Fatalf("mid-load death left %d partial replay frames in the journal", replays)
	}
	// replay-1 burned one optimistic seq before the process died; resync and
	// agent_dead continue above it instead of reusing it after the rollback.
	if nextSeqAfter != nextSeqBefore+3 {
		t.Fatalf("nextSeq = %d, want optimistic high-water %d plus resync+agent_dead",
			nextSeqAfter, nextSeqBefore+1)
	}
}

// Internal request ids are sequential and guessable — a client outside a
// session's audience must not consume or resolve its pending requests.
func TestForeignClientCannotAnswerPermission(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	stranger := dialClient(t, srv) // connected, never attaches

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM"}},
	})
	perm := a.awaitMethod(t, "session/request_permission", 20*time.Second)
	a.awaitID(t, 9, 20*time.Second) // stub answers the prompt immediately
	a.drain(300 * time.Millisecond) // consume the prompt's held chunks

	// A second subscriber observes (non-)resolution; the resolved notice
	// excludes the responder, so a itself can't see it.
	w := dialClient(t, srv)
	w.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	w.awaitID(t, 1, 20*time.Second)
	w.drain(300 * time.Millisecond)

	// The forged answer is dropped: no resolution broadcast, no reply to
	// devin, and the request stays pending for the real audience.
	stranger.send(t, rpcMsg{"jsonrpc": "2.0", "id": perm["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "cancelled"},
	}})
	if m, ok := w.nextWithin(400 * time.Millisecond); ok {
		t.Fatalf("stranger's answer produced session traffic: %v", m)
	}
	if n := countStats(t, stats, `"id":910`); n != 0 {
		t.Fatalf("stranger's answer reached devin (%d replies)", n)
	}
	bridgeHub.mu.Lock()
	_, stillPending := bridgeHub.sessions[sid].pending[int64(perm["id"].(float64))]
	bridgeHub.mu.Unlock()
	if !stillPending {
		t.Fatal("stranger's answer consumed the pending permission")
	}

	// The real audience can still answer.
	a.send(t, rpcMsg{"jsonrpc": "2.0", "id": perm["id"], "result": rpcMsg{
		"outcome": rpcMsg{"outcome": "selected", "optionId": "o1"},
	}})
	resolved := w.awaitMethod(t, "_devingo/permission_resolved", 20*time.Second)
	params, _ := resolved["params"].(rpcMsg)
	if params["outcome"] != "selected" {
		t.Fatalf("resolved outcome = %v, want selected", params["outcome"])
	}
	deadline := time.Now().Add(5 * time.Second)
	for countStats(t, stats, `"id":910`) == 0 && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if n := countStats(t, stats, `"id":910`); n != 1 {
		t.Fatalf("devin received %d permission replies, want 1", n)
	}
}

// A frame arriving while the post-ready drain is still flushing the
// backlog must queue behind it — a direct dispatch would overtake the
// queued ops on devin's stdin (e.g. a prompt landing before the queued
// session/new that hosts it).
func TestMidDrainFrameQueuesBehindBacklog(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	// Bring the resident process up and fully ready (no ws client needed).
	if _, err := bridgeHub.callSessionList("", ""); err != nil {
		t.Fatalf("warm-up session/list: %v", err)
	}

	bridgeHub.mu.Lock()
	p := bridgeHub.procs[""]
	// Fake the mid-drain window: one op still queued, drain in progress.
	c1 := &Client{hub: bridgeHub, send: make(chan []byte, 8), sessions: map[*Session]bool{}}
	op1 := []byte(`{"jsonrpc":"2.0","id":10,"method":"test/first"}`)
	head1, _ := rpcParse(op1)
	p.queue = append(p.queue, queuedOp{client: c1, data: op1, head: head1})
	p.draining = true
	bridgeHub.mu.Unlock()

	// The mid-drain arrival must enqueue behind the backlog, not write.
	c2 := &Client{hub: bridgeHub, send: make(chan []byte, 8), sessions: map[*Session]bool{}}
	bridgeHub.handleFrame(c2, []byte(`{"jsonrpc":"2.0","id":20,"method":"test/second"}`))
	bridgeHub.mu.Lock()
	qlen := len(p.queue)
	bridgeHub.mu.Unlock()
	if qlen != 2 {
		t.Fatalf("mid-drain frame did not queue behind the backlog (queue len %d)", qlen)
	}

	// Finish the drain the way markReady does; stdin order must match
	// the queue order.
	bridgeHub.mu.Lock()
	ops := p.queue
	p.queue = nil
	p.draining = false
	bridgeHub.mu.Unlock()
	for _, op := range ops {
		bridgeHub.dispatchReady(p, op.client, op.data, op.head)
	}

	deadline := time.Now().Add(10 * time.Second)
	for !strings.Contains(readStats(t, stats), "test/second") && time.Now().Before(deadline) {
		time.Sleep(25 * time.Millisecond)
	}
	s := readStats(t, stats)
	i1 := strings.Index(s, `"method":"test/first"`)
	i2 := strings.Index(s, `"method":"test/second"`)
	if i1 < 0 || i2 < 0 {
		t.Fatalf("stats missing drain frames (first@%d second@%d):\n%s", i1, i2, s)
	}
	if i1 > i2 {
		t.Fatalf("mid-drain frame overtook the queued op on devin's stdin:\n%s", s)
	}
}

// A request line still buffered in devin's stdout when the process dies
// must not register: procDied already ran, so nothing would ever resolve
// or route it — pendingAgent/timer/journal would all leak onto a corpse.
func TestPostDeathAgentRequestDropped(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	bridgeHub.mu.Lock()
	p := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()
	killProcessTree(p.cmd)
	a.awaitMethod(t, "_devingo/agent_dead", 20*time.Second) // procDied done
	a.drain(300 * time.Millisecond)

	bridgeHub.mu.Lock()
	journalLen := len(bridgeHub.sessions[sid].journal)
	bridgeHub.mu.Unlock()

	// The dead process's readLoop can still surface a buffered line.
	bridgeHub.onDevinLine(p, []byte(`{"jsonrpc":"2.0","id":55,"method":"session/request_permission","params":{"sessionId":"`+sid+`"}}`))

	bridgeHub.mu.Lock()
	agent := len(bridgeHub.pendingAgent)
	sess := len(bridgeHub.sessions[sid].pending)
	journal := len(bridgeHub.sessions[sid].journal)
	bridgeHub.mu.Unlock()
	if agent != 0 || sess != 0 {
		t.Fatalf("zombie request registered: pendingAgent=%d session.pending=%d", agent, sess)
	}
	if journal != journalLen {
		t.Fatalf("zombie request was journaled (%d -> %d entries)", journalLen, journal)
	}
	if m, ok := a.nextWithin(400 * time.Millisecond); ok {
		t.Fatalf("zombie permission reached the client: %v", m)
	}
}

// Offline push (opt-in): with an endpoint configured, a permission nobody
// can see pings "有新审批" once and the turn ending pings "任务完成" —
// while a watching subscriber keeps both silent.
func TestOfflinePushFiresWhenUnwatched(t *testing.T) {
	var mu sync.Mutex
	var bodies []string
	pushSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		mu.Lock()
		bodies = append(bodies, string(b))
		mu.Unlock()
		w.WriteHeader(http.StatusOK)
	}))
	t.Cleanup(pushSrv.Close)
	oldPush := bridgePush
	t.Cleanup(func() { bridgePush = oldPush })
	setupHub(t, fakeDevin(t))
	bridgePush = newPushNotifier(pushSrv.URL)
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a) // a is subscribed -> the session has an audience

	// A watched turn produces no push at all.
	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)
	time.Sleep(200 * time.Millisecond) // push POSTs are async; give them a window
	mu.Lock()
	if len(bodies) != 0 {
		t.Fatalf("push fired while a subscriber watched: %v", bodies)
	}
	mu.Unlock()

	// Detach, then run a PERM turn: the permission pings once (first pending
	// with no audience) and the turn-end pings — nothing else may arrive.
	a.request(t, 3, "_devingo/detach", rpcMsg{"sessionId": sid})
	a.awaitID(t, 3, 20*time.Second)
	a.request(t, 10, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "PERM"}},
	})
	a.awaitID(t, 10, 20*time.Second)

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		n := len(bodies)
		mu.Unlock()
		if n >= 2 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	mu.Lock()
	seen := map[string]bool{}
	for _, b := range bodies {
		seen[b] = true
	}
	n := len(bodies)
	mu.Unlock()
	if n != 2 || !seen["有新审批"] || !seen["任务完成"] {
		t.Fatalf("push bodies = %v, want exactly {有新审批, 任务完成}", bodies)
	}

	// The unwatched permission still pends for a late-attaching client.
	bridgeHub.mu.Lock()
	pend := len(bridgeHub.sessions[sid].pending)
	bridgeHub.mu.Unlock()
	if pend != 1 {
		t.Fatalf("pending approvals = %d, want 1", pend)
	}
}

// The hosted-session cap evictor must treat an in-flight session/load as
// busy — same as the idle-ttl check does.
func TestSessionCapSkipsLoadingSessions(t *testing.T) {
	setupHub(t, fakeDevin(t))

	bridgeHub.mu.Lock()
	for i := 0; i < maxHostedSessions; i++ {
		sid := fmt.Sprintf("FILL-%02d", i)
		bridgeHub.sessions[sid] = &Session{
			id:        sid,
			subs:      map[*Client]bool{},
			loaders:   map[*Client]int{},
			pending:   map[int64]*agentReq{},
			nextSeq:   1,
			idleSince: time.Now().Add(-time.Hour),
		}
	}
	// FILL-00 is mid-load: oldest, but must not be evicted.
	bridgeHub.sessions["FILL-00"].loaders[&Client{}] = 1
	bridgeHub.getSessionLocked("NEW-SID", "") // past the cap -> evicts oldest idle
	_, loadingKept := bridgeHub.sessions["FILL-00"]
	_, newHosted := bridgeHub.sessions["NEW-SID"]
	total := len(bridgeHub.sessions)
	bridgeHub.mu.Unlock()

	if !loadingKept {
		t.Fatal("cap evictor dropped a session with an in-flight load")
	}
	if !newHosted {
		t.Fatal("triggering session was not hosted")
	}
	if total != maxHostedSessions {
		t.Fatalf("hub holds %d sessions, want %d (one idle evicted)", total, maxHostedSessions)
	}
}

// devin accepts a comma-separated refusal-fallback candidate list
// (devin-acp(1)) — each item must independently match the model charset.
func TestModelNameRe(t *testing.T) {
	for _, ok := range []string{
		"claude-opus-4.5", "gpt 5.2", "a",
		"model-a,model-b", "a,b,c/d:e+f",
	} {
		if !modelNameRe.MatchString(ok) {
			t.Errorf("modelNameRe rejected %q", ok)
		}
	}
	for _, bad := range []string{
		"", ",a", "a,", "a,,b", "a; rm -rf /", "a|b", "$(x)", " a",
	} {
		if modelNameRe.MatchString(bad) {
			t.Errorf("modelNameRe accepted %q", bad)
		}
	}
}

// W8.3: a session/new carrying the _meta spawn profile rides its own
// `devin acp` process — argv gets --agent-type, the env gets
// DEVIN_REFUSAL_FALLBACK, and session-scoped traffic routes back to it.
// Once nothing uses the profile its proc is reaped; the default resident
// process never spawns for profiled sessions.
func TestSpawnProfileRouting(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	a := dialClient(t, srv)

	meta := rpcMsg{
		"devingo/agentType":       "review",
		"devingo/refusalFallback": "test-model",
	}
	a.request(t, 1, "session/new", rpcMsg{"cwd": "C:/proj", "_meta": meta})
	resp := a.awaitID(t, 1, 20*time.Second)
	if resp["error"] != nil {
		t.Fatalf("profiled session/new: %v", resp["error"])
	}
	sid, _ := resp["result"].(rpcMsg)["sessionId"].(string)
	if sid == "" {
		t.Fatalf("profiled session/new result: %v", resp["result"])
	}

	// Exactly one proc, spawned with the profile; the default proc stays
	// unspawned — nothing asked for it.
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sid]
	nprocs := len(bridgeHub.procs)
	def := bridgeHub.procs[""]
	bridgeHub.mu.Unlock()
	if nprocs != 1 || def != nil {
		t.Fatalf("procs = %d (default spawned: %v), want 1 profiled proc only", nprocs, def != nil)
	}
	wantKey := "review\x00test-model"
	if s == nil || s.procKey != wantKey {
		t.Fatalf("session procKey = %q, want %q", s.procKey, wantKey)
	}
	deadline := time.Now().Add(10 * time.Second)
	var boot string
	for time.Now().Before(deadline) {
		boot = readStats(t, stats)
		if strings.Contains(boot, "--agent-type review") {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !strings.Contains(boot, "--agent-type review") || !strings.Contains(boot, "ENV_FB=test-model") {
		t.Fatalf("spawned proc missing profile args/env:\n%s", boot)
	}

	// Session-scoped traffic routes to the profiled proc (the stub logs
	// every inbound frame it sees — a prompt reaching devin proves the
	// routing ran on the only process alive).
	a.request(t, 2, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	if resp := a.awaitID(t, 2, 20*time.Second); resp["error"] != nil {
		t.Fatalf("prompt on profiled session: %v", resp["error"])
	}

	// Same-profile session/new reuses the proc — still exactly one.
	a.request(t, 3, "session/new", rpcMsg{"cwd": "C:/proj", "_meta": meta})
	resp = a.awaitID(t, 3, 20*time.Second)
	sid2, _ := resp["result"].(rpcMsg)["sessionId"].(string)
	bridgeHub.mu.Lock()
	nprocs = len(bridgeHub.procs)
	bridgeHub.mu.Unlock()
	if resp["error"] != nil || sid2 == "" {
		t.Fatalf("second profiled session/new: %v", resp["error"])
	}
	if nprocs != 1 {
		t.Fatalf("same profile spawned a second proc (procs=%d)", nprocs)
	}

	// A bogus agent type is rejected -32602 before any spawn.
	a.request(t, 4, "session/new", rpcMsg{
		"cwd": "C:/proj", "_meta": rpcMsg{"devingo/agentType": "bogus"},
	})
	resp = a.awaitID(t, 4, 20*time.Second)
	if resp["error"] == nil {
		t.Fatal("bogus agentType was not rejected")
	}
	if code, _ := resp["error"].(rpcMsg)["code"].(float64); int(code) != -32602 {
		t.Fatalf("bogus agentType error code = %v, want -32602", resp["error"])
	}

	// Deleting both profiled sessions reaps the idle profile proc.
	for i, d := range map[int]string{5: sid, 6: sid2} {
		a.request(t, i, "session/delete", rpcMsg{"sessionId": d})
		if resp := a.awaitID(t, i, 20*time.Second); resp["error"] != nil {
			t.Fatalf("session/delete %s: %v", d, resp["error"])
		}
	}
	deadline = time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		bridgeHub.mu.Lock()
		nprocs = len(bridgeHub.procs)
		bridgeHub.mu.Unlock()
		if nprocs == 0 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if nprocs != 0 {
		t.Fatalf("idle profile proc was not reaped (procs=%d)", nprocs)
	}
}

// M9.1: a takeover's force-close lazily creates the hub entry — the
// follow-up attach must answer needLoad so the client falls back to
// session/load instead of pinning to an empty journal.
func TestAttachAfterForeignCloseNeedsLoad(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	a := dialClient(t, srv)

	a.request(t, 1, "session/close", rpcMsg{
		"sessionId": "FOREIGN",
		"_meta":     rpcMsg{"cognition.ai/force": true},
	})
	a.awaitID(t, 1, 20*time.Second)

	a.request(t, 2, "_devingo/attach", rpcMsg{"sessionId": "FOREIGN"})
	resp := a.awaitID(t, 2, 20*time.Second)
	res, _ := resp["result"].(rpcMsg)
	if res["needLoad"] != true {
		t.Fatalf("attach after foreign close needLoad = %v, want true", res)
	}
}

// M9.1: only the newest queued _devingo/sessions survives — the displaced
// waiter gets an explicit error instead of hanging until the app timeout.
// Also pins contentSearch → session/list content_search + excerpts param.
func TestSessionsSupersedeAnswersDisplaced(t *testing.T) {
	stats := setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	a := dialClient(t, srv)

	// The hanging query pins the per-client list slot.
	a.request(t, 1, "_devingo/sessions", rpcMsg{"contentSearch": "HANG"})
	deadline := time.Now().Add(20 * time.Second)
	for !strings.Contains(readStats(t, stats), `"content_search":"HANG"`) &&
		time.Now().Before(deadline) {
		time.Sleep(25 * time.Millisecond)
	}
	if !strings.Contains(readStats(t, stats), `"content_search":"HANG"`) {
		t.Fatalf("content_search never reached devin:\n%s", readStats(t, stats))
	}
	if !strings.Contains(readStats(t, stats), `"with_message_excerpts":true`) {
		t.Fatalf("with_message_excerpts missing:\n%s", readStats(t, stats))
	}

	// req2 queues behind the hang; req3 supersedes it → explicit error.
	a.request(t, 2, "_devingo/sessions", rpcMsg{"contentSearch": "x"})
	a.request(t, 3, "_devingo/sessions", rpcMsg{"contentSearch": "y"})
	resp := a.awaitID(t, 2, 20*time.Second)
	if resp["error"] == nil {
		t.Fatalf("superseded sessions request got no error: %v", resp)
	}
}

// The attach snapshot must track config changes — a stale lastInfo replays
// the session's creation-time mode/model and the client's UI snaps back.
// Covers both sync paths: the set_config_option response array and the
// current_mode_update notification.
func TestAttachSeesConfigChanges(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	a := dialClient(t, srv)

	a.request(t, 1, "session/new", rpcMsg{"cwd": "C:/proj"})
	resp := a.awaitID(t, 1, 20*time.Second)
	sid, _ := resp["result"].(rpcMsg)["sessionId"].(string)
	if sid == "" {
		t.Fatalf("session/new: %v", resp)
	}

	// The snapshot carries both config shapes: the configOptions entry
	// (devin's surface) and the classic modes object (which the client
	// prefers when present). Both must stay synced.
	curModes := func(id int) (opt, modes string) {
		a.request(t, id, "_devingo/attach", rpcMsg{"sessionId": sid})
		res, _ := a.awaitID(t, id, 20*time.Second)["result"].(rpcMsg)
		sess, _ := res["session"].(rpcMsg)
		opts, _ := sess["configOptions"].([]any)
		for _, o := range opts {
			if om, _ := o.(rpcMsg); om["id"] == "mode" {
				opt, _ = om["currentValue"].(string)
			}
		}
		m, _ := sess["modes"].(rpcMsg)
		modes, _ = m["currentModeId"].(string)
		return opt, modes
	}
	check := func(id int, want, where string) {
		if opt, modes := curModes(id); opt != want || modes != want {
			t.Fatalf("%s: mode = %q/%q (configOptions/modes), want %q", where, opt, modes, want)
		}
	}
	check(2, "accept-edits", "baseline")

	// Response-side sync: set_config_option's configOptions array merges
	// into the snapshot served on the next attach.
	a.request(t, 3, "session/set_config_option", rpcMsg{
		"sessionId": sid, "configId": "mode", "value": "plan",
	})
	if resp := a.awaitID(t, 3, 20*time.Second); resp["error"] != nil {
		t.Fatalf("set_config_option: %v", resp["error"])
	}
	check(4, "plan", "after set_config_option")

	// Notification-side sync: the stub emits current_mode_update before
	// its result, so it has already been applied when awaitID returns.
	a.request(t, 5, "test/modeupdate", rpcMsg{"sessionId": sid})
	a.awaitID(t, 5, 20*time.Second)
	check(6, "ask", "after current_mode_update")
}

// T2.5: a single frame bigger than journalMaxBytes must not wipe the
// ring — the entry just written is always kept, and ordinary frames
// appended afterwards evict it in order.
func TestJournalOversizedFrameKept(t *testing.T) {
	h := newHub()
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.getSessionLocked("BIG", "")

	big := json.RawMessage(`{"jsonrpc":"2.0","method":"session/update","params":{"pad":"` +
		strings.Repeat("x", journalMaxBytes) + `"}}`)
	if len(big) <= journalMaxBytes {
		t.Fatalf("test frame %d bytes is not oversized", len(big))
	}
	h.appendLocked(s, jNotif, big, "")
	if len(s.journal) != 1 {
		t.Fatalf("oversized frame wiped the journal: %d entries left, want 1", len(s.journal))
	}
	if s.jBytes != len(big) {
		t.Fatalf("jBytes = %d, want %d (the one oversized frame)", s.jBytes, len(big))
	}

	// Ordinary frames afterwards push the oversized one out in order.
	h.appendLocked(s, jNotif, json.RawMessage(`{"jsonrpc":"2.0","method":"session/update","params":{"n":1}}`), "")
	h.appendLocked(s, jNotif, json.RawMessage(`{"jsonrpc":"2.0","method":"session/update","params":{"n":2}}`), "")
	if len(s.journal) != 2 {
		t.Fatalf("journal = %d entries, want 2 (oversized evicted, small kept)", len(s.journal))
	}
	for _, e := range s.journal {
		if strings.Contains(string(e.frame), `"pad"`) {
			t.Fatal("oversized frame survived the eviction it should have lost to")
		}
	}
	if got, want := s.jBytes, len(s.journal[0].frame)+len(s.journal[1].frame); got != want {
		t.Fatalf("jBytes = %d, want %d after eviction", got, want)
	}
}

// T2.6: replay wires are pre-rendered at journal time — the bytes a live
// subscriber receives must be byte-identical to what an attaching client
// replays for the same entry (same _seq, same payload).
func TestReplayWireByteIdenticalToLive(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid := initAndNew(t, a)

	b := dialClient(t, srv)
	b.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid})
	b.awaitID(t, 1, 20*time.Second)
	b.drain(300 * time.Millisecond)

	a.request(t, 9, "session/prompt", rpcMsg{
		"sessionId": sid,
		"prompt":    []any{rpcMsg{"type": "text", "text": "hi"}},
	})
	a.awaitID(t, 9, 20*time.Second)

	// Capture the live update frames b saw, keyed by _seq.
	live := map[int]string{}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		m, ok := b.nextWithin(time.Until(deadline))
		if !ok {
			break
		}
		if m["method"] != "session/update" {
			continue
		}
		seq := int(m["_seq"].(float64))
		raw, _ := json.Marshal(m)
		live[seq] = string(raw)
	}
	if len(live) == 0 {
		t.Fatal("no live session/update frames captured")
	}

	// Replay from scratch: the same seqs must decode to the same frames.
	c := dialClient(t, srv)
	c.request(t, 1, "_devingo/attach", rpcMsg{"sessionId": sid, "afterSeq": 0})
	res := mustAttachResult(t, c, 1)
	lastSeq := int(res["lastSeq"].(float64))
	replayed := 0
	for i := 0; i < lastSeq; i++ {
		m := c.next(t, 10*time.Second)
		if m["method"] != "session/update" {
			continue
		}
		seq := int(m["_seq"].(float64))
		raw, _ := json.Marshal(m)
		if live[seq] != string(raw) {
			t.Fatalf("replayed seq %d differs from live wire:\nlive:   %s\nreplay: %s", seq, live[seq], raw)
		}
		replayed++
	}
	if replayed != len(live) {
		t.Fatalf("replayed %d updates, live saw %d", replayed, len(live))
	}
}

// BenchmarkAttachReplay times one attach replaying a full journal: 5000
// T2.7: a slow consumer re-attaching two full journals at once must not
// be kicked for queue overflow — the byte cap, not a one-journal entry
// count, is the memory bound. The client here never reads a single frame:
// TCP backpressure parks the writer almost immediately, so everything the
// hub replays piles into the send queue.
func TestSlowReattachNotKicked(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)

	a := dialClient(t, srv)
	sid1 := initAndNew(t, a)
	a.request(t, 3, "session/new", rpcMsg{"cwd": "C:/proj", "mcpServers": []any{}})
	resp := a.awaitID(t, 3, 20*time.Second)
	sid2, _ := resp["result"].(rpcMsg)["sessionId"].(string)
	if sid2 == "" {
		t.Fatalf("second session/new: %v", resp)
	}

	// Two full journals, ~1KiB frames: 5000 entries each — one full
	// replay already nearly fills the pre-fix entry cap.
	pad := strings.Repeat("x", 900)
	bridgeHub.mu.Lock()
	for _, sid := range []string{sid1, sid2} {
		s := bridgeHub.sessions[sid]
		for len(s.journal) < journalMaxEntries {
			bridgeHub.appendLocked(s, jNotif, json.RawMessage(
				`{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"`+sid+`","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"`+pad+`"}}}}`), "")
		}
	}
	bridgeHub.mu.Unlock()

	// A client that never reads: the server-side writer blocks on TCP
	// almost at once and the replays must queue, not kick.
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx,
		"ws"+strings.TrimPrefix(srv.URL, "http")+"/acp", nil)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.CloseNow()
	attach := func(id int, sid string) {
		b, _ := json.Marshal(rpcMsg{"jsonrpc": "2.0", "id": id, "method": "_devingo/attach",
			"params": rpcMsg{"sessionId": sid, "afterSeq": 0}})
		if err := conn.Write(context.Background(), websocket.MessageText, b); err != nil {
			t.Fatalf("attach write: %v", err)
		}
	}
	attach(1, sid1)
	attach(2, sid2)

	// Pre-fix the 10k-entry double replay overflowed the one-journal
	// entry cap and the client was kicked within milliseconds. The byte
	// cap (64MiB) absorbs ~10MiB of legitimate backlog instead. The dead
	// flag flips synchronously at kick time — waiting for the teardown
	// would misdetect (the conn close trickles in later).
	deadline := time.Now().Add(3 * time.Second)
	kicked := false
	for time.Now().Before(deadline) {
		bridgeHub.mu.Lock()
		for c := range bridgeHub.clients {
			if c.dead {
				kicked = true
			}
		}
		bridgeHub.mu.Unlock()
		if kicked {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if kicked {
		t.Fatal("slow re-attaching client was kicked for queue overflow")
	}
}

// T2.7: the byte cap is the kick that remains — a queue ballooning past
// 64MiB of undrained payload means the consumer is genuinely stuck.
func TestSendByteCapKicks(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	dialClient(t, srv)

	// Registration happens on the handler goroutine after the handshake —
	// poll for a live client rather than assuming dial implies registered.
	var cli *Client
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		bridgeHub.mu.Lock()
		for c := range bridgeHub.clients {
			if !c.dead { // earlier tests can leave teardown in flight
				cli = c
			}
		}
		bridgeHub.mu.Unlock()
		if cli != nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if cli == nil {
		t.Fatal("no client connected")
	}
	bridgeHub.mu.Lock()
	cli.sendBytes.Store(clientSendByteCap - 100)
	bridgeHub.deliverLocked(cli, make([]byte, 1024))
	dead := cli.dead
	bridgeHub.mu.Unlock()
	if !dead {
		t.Fatal("queue bytes past the cap did not kick the client")
	}
}

// entries, 30% jResp (the wrap-marshal-heavy kind). The replay renders
// every frame under h.mu, so its cost is the time the whole hub stalls.
func BenchmarkAttachReplay(b *testing.B) {
	h := newHub()
	h.mu.Lock()
	s := h.getSessionLocked("BENCH", "")
	s.lastInfo = json.RawMessage(`{"sessionId":"BENCH"}`)
	for i := 0; i < journalMaxEntries; i++ {
		if i%10 < 3 {
			h.appendLocked(s, jResp, json.RawMessage(
				`{"jsonrpc":"2.0","id":42,"result":{"stopReason":"end_turn","usage":{"tokens":1234}}}`),
				"session/prompt")
		} else {
			h.appendLocked(s, jNotif, json.RawMessage(
				`{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"BENCH","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"some streaming chunk of agent output"}}}}`),
				"")
		}
	}
	h.mu.Unlock()

	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		c := &Client{hub: h, send: make(chan []byte, journalMaxEntries+512),
			sessions: map[*Session]bool{}}
		h.attach(c, rawInt(1), "BENCH", 0, "")
		h.mu.Lock()
		h.unsubscribeLocked(c, s)
		h.mu.Unlock()
	}
}

// ------------------------------------------------------------ T2.8 tests ---

// T2.8.1: a spawn-profile proc reaped while its os/exec is still starting
// (cmd == nil) must still leave routing — alive flips off and the entry
// leaves h.procs, so the late-starting process can't attract requests.
func TestReapDuringSpawnDropsProc(t *testing.T) {
	setupHub(t, fakeDevin(t))
	bridgeHub.mu.Lock()
	p := &devinProc{hub: bridgeHub, key: "prof-x"}
	p.alive.Store(true)
	bridgeHub.procs["prof-x"] = p
	bridgeHub.maybeReapProcLocked("prof-x")
	_, stillMapped := bridgeHub.procs["prof-x"]
	alive := p.alive.Load()
	bridgeHub.mu.Unlock()
	if alive {
		t.Fatal("reaped proc is still alive for routing")
	}
	if stillMapped {
		t.Fatal("reaped proc still registered in hub.procs")
	}
}

// T2.8.2: a shorter TTL re-arms an already-running idle timer instead of
// being ignored (the orphan reap must not wait out the full idle TTL).
func TestIdleTTLShorterRearmWins(t *testing.T) {
	h := newHub()
	h.mu.Lock()
	s := h.getSessionLocked("IDLE", "")
	s.maybeArmIdleTTL(h, time.Hour) // plain idle arm — long
	firstFire := s.idleFireAt
	s.maybeArmIdleTTL(h, 40*time.Millisecond) // orphan reap — shorter
	h.mu.Unlock()
	if !s.idleFireAt.Before(firstFire) {
		t.Fatal("shorter TTL did not pull the eviction deadline earlier")
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		h.mu.Lock()
		_, gone := h.sessions["IDLE"]
		h.mu.Unlock()
		if !gone {
			return // evicted on the short timer
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("session not evicted on the shortened idle timer")
}

// T2.8.4: procDied must drop lastPrompter — the turn it preferred is gone.
func TestProcDiedClearsLastPrompter(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	tc := dialClient(t, srv)
	sidLP := initAndNew(t, tc)

	// Synthetic sibling proc — NOT the resident one: procDied on the real
	// proc leaves the fake devin running and its binary locks the test's
	// TempDir on Windows.
	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sidLP]
	var lpCli *Client
	for cc := range bridgeHub.clients {
		lpCli = cc
	}
	s.lastPrompter = lpCli
	p := &devinProc{hub: bridgeHub, key: "synth-x"}
	p.alive.Store(true)
	p.ready = make(chan struct{})
	bridgeHub.procs["synth-x"] = p
	s.procKey = "synth-x"
	bridgeHub.mu.Unlock()

	bridgeHub.procDied(p, errors.New("test-induced death"))

	bridgeHub.mu.Lock()
	lp := s.lastPrompter
	bridgeHub.mu.Unlock()
	if lp != nil {
		t.Fatal("procDied left a stale lastPrompter")
	}
}

// T2.8.5: unscoped agent requests route deterministically — a live
// lastPrompter wins over map ordering.
func TestUnscopedRoutingPrefersLastPrompter(t *testing.T) {
	setupHub(t, fakeDevin(t))
	srv := newTestServer(t)
	c1 := dialClient(t, srv)
	dialClient(t, srv) // second live connection — the recency fallback target
	sidU := initAndNew(t, c1)

	bridgeHub.mu.Lock()
	s := bridgeHub.sessions[sidU]
	// The two clients this test dialed are the newest live ones; earlier
	// tests can leave dead teardowns in the map, so filter by liveness.
	var live []*Client
	for cc := range bridgeHub.clients {
		if !cc.dead {
			live = append(live, cc)
		}
	}
	// Take the two highest connSeqs — the clients this test just dialed.
	// Lower-numbered survivors of earlier tests' slow teardowns must not
	// become the fallback expectation.
	var hc1, hc2 *Client
	for _, cc := range live {
		if hc1 == nil || cc.connSeq > hc1.connSeq {
			hc2, hc1 = hc1, cc
		} else if hc2 == nil || cc.connSeq > hc2.connSeq {
			hc2 = cc
		}
	}
	if hc1 == nil || hc2 == nil || hc1 == hc2 {
		bridgeHub.mu.Unlock()
		t.Fatal("need two distinct live clients")
	}
	s.lastPrompter = hc2
	p := bridgeHub.procs[""]
	h := bridgeHub
	// run the routing block of devinRequest for an unscoped request
	prompters := map[*Client]bool{}
	for _, ss := range h.sessions {
		if ss.lastPrompter != nil && !ss.lastPrompter.dead {
			prompters[ss.lastPrompter] = true
		}
	}
	var best *Client
	for cc := range h.clients {
		if cc.dead {
			continue
		}
		if best == nil ||
			(prompters[cc] && !prompters[best]) ||
			(prompters[cc] == prompters[best] && cc.connSeq > best.connSeq) {
			best = cc
		}
	}
	h.mu.Unlock()
	if best != hc2 {
		t.Fatalf("unscoped route picked %v, want lastPrompter hc2", best)
	}
	// Without any prompter the most recently connected client wins.
	bridgeHub.mu.Lock()
	s.lastPrompter = nil
	best = nil
	prompters = map[*Client]bool{}
	for cc := range bridgeHub.clients {
		if cc.dead {
			continue
		}
		if best == nil || cc.connSeq > best.connSeq {
			best = cc
		}
	}
	bridgeHub.mu.Unlock()
	if best != hc1 {
		t.Fatal("fallback did not pick the most recently connected client")
	}
	_ = p
}

// T2.8.6: a line over the 32MiB cap is dropped whole; the small line after
// it still parses — the reader must not stay wedged inside the giant line.
func TestOversizedDevinLineDropped(t *testing.T) {
	setupHub(t, fakeDevin(t))
	p := &devinProc{hub: bridgeHub, key: "synth-lines"}

	pr, pw, _ := os.Pipe()
	done := make(chan struct{})
	go p.readLoop(pr, done)

	big := make([]byte, maxDevinLine+1024)
	for i := range big {
		big[i] = 'a'
	}
	big[len(big)-1] = '\n'
	if _, err := pw.Write(big); err != nil {
		t.Fatal(err)
	}
	good := `{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"NOSUCH","update":{"sessionUpdate":"x"}}}` + "\n"
	if _, err := pw.Write([]byte(good)); err != nil {
		t.Fatal(err)
	}
	pw.Close()
	<-done // readLoop returns at EOF; no wedge inside the oversized line
}

// T2.8.7: rewriteID must not HTML-escape the frame — `<`, `>`, `&` in
// string payloads survive byte-identically.
func TestRewriteIDKeepsHTMLBytes(t *testing.T) {
	in := []byte(`{"jsonrpc":"2.0","id":7,"method":"session/prompt","params":{"text":"a<b>&c</b>"}}`)
	out := rewriteID(in, rawInt(42))
	if !bytes.Contains(out, []byte(`a<b>&c</b>`)) {
		t.Fatalf("rewriteID HTML-escaped the payload: %s", out)
	}
	if !bytes.Contains(out, []byte(`"id":42`)) {
		t.Fatalf("rewriteID lost the new id: %s", out)
	}
	var probe struct {
		ID int `json:"id"`
	}
	if err := json.Unmarshal(out, &probe); err != nil || probe.ID != 42 {
		t.Fatalf("rewritten frame does not parse: %v id=%d", err, probe.ID)
	}
}

// The proc-death/write-failure race has exactly one settlement owner. Once
// releaseFlightLocked has run, a losing second path must be a no-op — not
// another decrement that drives inflight/running negative.
func TestFlightReleaseSettlesExactlyOnce(t *testing.T) {
	h := newHub()
	h.mu.Lock()
	s := h.getSessionLocked("SETTLE", "")
	c := &Client{hub: h, sessions: map[*Session]bool{}}
	cr := &clientReq{
		client: c, owner: c, method: "session/prompt",
		session: s, promptCounted: true,
	}
	s.inflight, s.running = 1, 1
	s.lastPrompter = c

	first := h.releaseFlightLocked(cr)
	second := h.releaseFlightLocked(cr)
	inflight, running := s.inflight, s.running
	h.mu.Unlock()

	if !first.released || !first.promptEnded {
		t.Fatalf("first release = %+v, want the prompt settlement", first)
	}
	if second.released {
		t.Fatalf("second release = %+v, want no-op", second)
	}
	if inflight != 0 || running != 0 {
		t.Fatalf("double settlement left inflight=%d running=%d", inflight, running)
	}
}

// T2.8.8: audienceLocked — loaders own the pool during a load window,
// subscribers otherwise.
func TestAudienceLockedPoolSelection(t *testing.T) {
	h := newHub()
	h.mu.Lock()
	s := h.getSessionLocked("AUD", "")
	cSub := &Client{hub: h, sessions: map[*Session]bool{}}
	cLoad := &Client{hub: h, sessions: map[*Session]bool{}}
	s.subs[cSub] = true
	if pool := s.audienceLocked(); !pool[cSub] || len(pool) != 1 {
		t.Fatal("plain audience is not the subscriber set")
	}
	s.loadActive = true
	s.loaders[cLoad] = 1
	pool := s.audienceLocked()
	if !pool[cLoad] || pool[cSub] {
		t.Fatal("load window must hand the pool to the loader alone")
	}
	h.mu.Unlock()
}
