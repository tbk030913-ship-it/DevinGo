// Session-hosting core (optimization task C1, plan A): ONE resident
// `devin acp` process hosts default sessions; sessions created with a
// `_meta` spawn profile (devingo/agentType, devingo/refusalFallback —
// W8.3) get their own per-profile process since `devin acp
// --agent-type`/`DEVIN_REFUSAL_FALLBACK` apply process-wide. The Hub owns
// the process
// lifecycle, proxies `initialize`/`authenticate` itself, demuxes the
// process's NDJSON stream by sessionId, journals per-session traffic into a
// sequence-numbered ring buffer, and fans events out to subscribed clients.
//
// Wire compat with plain-ACP clients: `initialize` is answered from the
// gateway's cached result, `authenticate` is acked when the resident process
// is already authenticated, every other request is forwarded with its id
// rewritten onto a gateway-internal sequence (mapped back on the response).
// Journaled frames reach clients with a top-level "_seq" field that plain
// ACP clients ignore. `_devingo/*` requests are gateway-private and never
// reach devin.
package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// journalMaxEntries/journalMaxBytes bound one session's event log. A
	// re-attaching client replaying past either bound is told needLoad and
	// falls back to `session/load` (devin's own replay).
	journalMaxEntries = 5000
	journalMaxBytes   = 8 << 20
	// maxHostedSessions caps sessions kept in the hub; past it the oldest
	// fully-idle session is evicted (released devin-side via session/close).
	maxHostedSessions = 32
	// initReadyTimeout bounds the resident process's gateway-side
	// initialize + authenticate handshake.
	initReadyTimeout = 2 * time.Minute
	// devinCallTimeout bounds the gateway's own calls into devin
	// (session/list for _devingo/sessions, session/close on eviction).
	devinCallTimeout = 45 * time.Second
	// clientSendBuffer is the entry-count backstop of one client's send
	// queue — sized for several full journal replays so a reconnecting
	// client re-attaching multiple sessions at once is not kicked for a
	// legitimate backlog (T2.7). The real memory bound is the byte cap.
	clientSendBuffer = 4*journalMaxEntries + 512
	// clientSendByteCap bounds the queued BYTES per client. 64MiB covers
	// eight maximal journal replays; a consumer that still overflows is
	// genuinely stuck — it gets kicked and must re-attach (the journal
	// keeps what it missed).
	clientSendByteCap = 64 << 20
)

// journal kinds.
const (
	jNotif = 'n' // agent notification (session/update, _devingo/* markers)
	jReq   = 'q' // pendingable agent->client request (permissions etc.)
	jResp  = 'r' // result of a session-scoped client->agent request
)

const gatewayVersion = "1.0.0-devingo"

type journalEntry struct {
	seq   uint64
	kind  byte
	frame json.RawMessage // RPC frame as clients see it (internal ids, NO _seq)
	// jResp only: the client request method the response answers. Carried
	// into the wrapped _devingo/event so subscribers can tell a real
	// prompt-result (a turn boundary) from any other session-scoped call's
	// response — an unrelated error frame is NOT a turn end.
	method string
	// Delivery wires rendered once at journal time: seqed is the frame
	// with "_seq" spliced in; wrapped (jResp only) is the _devingo/event
	// re-envelope for non-requester audiences. Attach replays stream up to
	// journalMaxEntries of these under h.mu — pre-rendering turns the
	// per-entry cost from two json.Marshal round-trips into a channel
	// send, so the lock is held for microseconds per entry instead of
	// microseconds of marshaling per entry.
	seqed   []byte
	wrapped []byte
}

// journalSnapshot is the pre-reset journal state of a session/load epoch
// transaction. Entries are immutable once appended, so copying the slice of
// entry values is enough — the frames they point at must not be rewritten.
type journalSnapshot struct {
	journal    []journalEntry
	jBytes     int
	nextSeq    uint64
	epoch      uint64
	epochStart uint64
}

// agentReq is an unanswered agent->client request (a permission prompt or a
// fs/terminal callback). It outlives individual client connections: the
// first client to reply wins, everyone else gets permission_resolved.
// session is nil for requests carrying no sessionId (unscoped).
type agentReq struct {
	id      int64           // internal id the clients see
	devinID json.RawMessage // id devin assigned
	proc    *devinProc      // the process the request arrived on — replies route back to it
	session *Session
	target  *Client         // unscoped requests: the one routed client, the only answerer
	seq     uint64          // journal seq of the request frame (0 when unscoped)
	frame   json.RawMessage // the request frame as forwarded (internal id)
	timer   *time.Timer
}

// clientReq tracks one in-flight client->agent (or gateway-internal)
// request so the response can be routed and journaled.
type clientReq struct {
	proc    *devinProc
	client  *Client // nil once the client is gone; kept for journal state
	owner   *Client // stable bookkeeping identity after client is cleared on disconnect
	origID  json.RawMessage
	method  string
	sid     string          // params.sessionId when session-scoped
	cwd     string          // params.cwd on session/new|load — the workspace root
	session *Session        // session marked in-flight at forward time (nil when unscoped)
	waiter  chan callResult // non-nil for the gateway's own calls
	fan     bool            // authenticate fan-out copy: response marks authed, never delivered (W8.3)
	// session/prompt incremented s.running at forward time — the response
	// side decrements only when this paired flag is set (`!` user-shell
	// prompts don't count: they run in the shell, not as a turn).
	promptCounted bool
	// Session bookkeeping is released exactly once. procDied and a racing
	// write failure can otherwise both settle the same request and drive
	// inflight/running negative.
	flightReleased bool
	// session/load only: watchdog for a devin process that stays alive but
	// never completes the replay. Stopped by releaseFlightLocked; the timer
	// re-validates the pending entry before killing anything.
	loadTimer *time.Timer
}

type callResult struct {
	frame json.RawMessage // full response frame (internal id)
	err   error
}

// Session is one hosted ACP session: its journal, subscribers, pending
// approvals and turn state. Created by session/new|load, lazily on any
// sessionId'd traffic, and survives process death (devin persists sessions
// agent-side — session/load re-hosts them).
type Session struct {
	id            string
	running       int   // in-flight session/prompt count (a turn per request)
	turnStartedAt int64 // Unix ms when running last went 0 -> 1; 0 when idle.
	// Kept across mid-turn prompt accruals (1 -> 2) so a
	// reconnecting client times the turn from its real
	// start, not from when it attached (C1 / T6.2).
	inflight int // in-flight session-scoped requests of any method
	subs     map[*Client]bool
	// One session/load at a time reaches devin; overlapping requests wait in
	// loadQueue. loadActive is the transaction/audience window and survives
	// the loader's disconnect — the agent-side replay cannot be un-started.
	// loaders is only the live audience/refcount used to route that replay.
	loadActive bool
	loadQueue  []queuedSessionLoad
	loaders    map[*Client]int
	cwd        string         // workspace root from session/new|load params — /fs/write resolves under it
	procKey    string         // spawn profile hosting this session — routes every session-scoped frame ("" = resident default)
	journal    []journalEntry // ring: oldest at index 0
	jBytes     int
	nextSeq    uint64 // 1-based; entry seq == nextSeq-1 after append
	// Journal epoch (T2.4): a session/load re-hosting an already-journaled
	// session replays the SAME history — appending it would double every
	// transcript. The journal is cleared at load start instead and the
	// replay becomes the new canonical history. Seqs keep climbing across
	// epochs (never restart at 1) so pre-reset cursors stay below every
	// new entry: an old client's incremental re-attach replays the full
	// fresh epoch — duplicates, but no worse than the pre-fix behavior —
	// while a reset-aware client re-reads from afterSeq=0. epochStart is
	// the first seq of the current epoch; a cursor older than that is
	// servable exactly while the ring still reaches back to it.
	epoch      uint64
	epochStart uint64
	// A load reset is transactional: the replay streams into the optimistic
	// new epoch, but the pre-reset journal is restored when that load fails.
	// Loads are serialized per session, so one transaction has exactly one
	// success/failure settling it.
	loadSnapshot *journalSnapshot
	pending      map[int64]*agentReq
	lastInfo     json.RawMessage // last session/new|load result (configOptions etc.), kept current by syncConfigLocked
	lastPrompter *Client         // preferred target for non-permission agent requests
	idleSince    time.Time       // when it last became idle (no subs/in-flight/pending)
	idleTimer    *time.Timer
	idleFireAt   time.Time     // deadline the current timer fires at — a shorter TTL pulls it earlier
	idleTTL      time.Duration // grace actually armed — the eviction log prints this, not the flag default
	// Prompt-stall watchdog (T2.3): lastDevinActivity stamps every devin
	// frame scoped to this session; stallTimer is armed while a prompt is
	// in flight. devin silent for a whole -prompt-stall window means the
	// turn is wedged — running would never count down otherwise.
	lastDevinActivity time.Time
	stallTimer        *time.Timer
}

// stallCancelGrace is how long devin gets to answer the prompt after the
// watchdog's session/cancel before the hub synthesizes the failure. A var
// so tests can shrink it; not a flag — the stall duration is the tunable.
var stallCancelGrace = 60 * time.Second

// loadWatchdogTTL bounds one serialized session/load. A devin process that
// remains alive but never answers would otherwise keep the session's load
// transaction (and every queued load) open forever. Tests shrink it; normal
// loads are far below two minutes even on large transcripts.
var loadWatchdogTTL = 2 * time.Minute

// devinProc is one resident `devin acp` process. The "" profile is the
// default process spawned on first demand; any other key (agentType +
// refusalFallback — W8.3) gets its own process since both settings are
// process-wide. ready closes once the gateway's initialize (+ authenticate)
// finished — initErr tells how.
type devinProc struct {
	hub             *Hub
	key             string // procKeyFor() encoding; "" = default
	agentType       string // validated --agent-type value, "" = default agent
	refusalFallback string // DEVIN_REFUSAL_FALLBACK env value
	cmd             *exec.Cmd
	pid             int
	stdin           io.Writer

	writeMu sync.Mutex
	// atomic: writeLine must read it without hub.mu (it already holds
	// writeMu; taking hub.mu there would invert the lock order).
	alive      atomic.Bool
	ready      chan struct{}
	draining   bool            // hub.mu: post-ready queue drain in progress
	initErr    error           // hub.mu; valid once ready is closed
	initResult json.RawMessage // cached `initialize` result for client handoffs
	authed     bool            // gateway (or a client) authenticated successfully
	queue      []queuedOp      // client frames waiting for ready/drain
}

type queuedOp struct {
	client *Client
	data   []byte // private copy — conn buffers are reused
	head   rpcHead
}

// queuedSessionLoad is a client load request held behind the session's
// active load. data is a private copy for the same reason as queuedOp.
type queuedSessionLoad struct {
	client *Client
	data   []byte
	head   rpcHead
}

type Hub struct {
	mu            sync.Mutex
	procs         map[string]*devinProc // by spawn-profile key; procs[""] is the default resident process
	sessions      map[string]*Session
	clients       map[*Client]bool
	pendingClient map[int64]*clientReq
	pendingAgent  map[int64]*agentReq
	nextID        int64
	clientSeq     int64
}

func newHub() *Hub {
	return &Hub{
		procs:         map[string]*devinProc{},
		sessions:      map[string]*Session{},
		clients:       map[*Client]bool{},
		pendingClient: map[int64]*clientReq{},
		pendingAgent:  map[int64]*agentReq{},
	}
}

// -------------------------------------------------------- spawn profile ---

// procKeyFor encodes a spawn profile (agent type + refusal fallback) into
// the procs map key. "" is the shared default process — the overwhelmingly
// common case — anything else gets an on-demand process per profile.
func procKeyFor(agentType, refusalFallback string) string {
	if agentType == "" && refusalFallback == "" {
		return ""
	}
	return agentType + "\x00" + refusalFallback
}

func parseProcKey(key string) (agentType, refusalFallback string) {
	if i := strings.IndexByte(key, 0); i >= 0 {
		return key[:i], key[i+1:]
	}
	return key, ""
}

// knownAgentTypes are the `devin acp --agent-type` values the gateway
// accepts (devin-strings.txt: "The type of agent to run"). The value lands
// verbatim in spawn argv — a closed set is the validation.
var knownAgentTypes = map[string]bool{
	"review":     true,
	"codemap":    true,
	"summarizer": true,
}

// modelNameRe bounds a refusal-fallback model name — devin accepts a
// comma-separated candidate list (devin-acp(1)), so each item must match.
// It rides the spawn env (DEVIN_REFUSAL_FALLBACK), not a shell, but the
// charset check keeps junk from silently spawning a doomed process.
var modelNameRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9 ._:\-+/]{0,63}(,[A-Za-z0-9][A-Za-z0-9 ._:\-+/]{0,63})*$`)

// spawnProfile reads the _devingo spawn profile out of params._meta:
// {"devingo/agentType": "review"|"codemap"|"summarizer",
//
//	"devingo/refusalFallback": "<model>"} — both optional, "default"/"" mean
//
// the resident process. A non-empty reject means the request is malformed.
func spawnProfile(head rpcHead) (agentType, refusalFallback, reject string) {
	if len(head.Params.Meta) == 0 {
		return "", "", ""
	}
	var meta struct {
		AgentType       string `json:"devingo/agentType"`
		RefusalFallback string `json:"devingo/refusalFallback"`
	}
	if err := json.Unmarshal(head.Params.Meta, &meta); err != nil {
		return "", "", "invalid _meta"
	}
	switch meta.AgentType {
	case "", "default":
	default:
		if !knownAgentTypes[meta.AgentType] {
			return "", "", "unknown agentType " + strconv.Quote(meta.AgentType)
		}
		agentType = meta.AgentType
	}
	if meta.RefusalFallback != "" {
		if !modelNameRe.MatchString(meta.RefusalFallback) {
			return "", "", "invalid refusalFallback model name"
		}
		refusalFallback = meta.RefusalFallback
	}
	return agentType, refusalFallback, ""
}

// frameProcKeyLocked picks the spawn profile a client frame routes to.
// session/new|load honor the _meta profile (validated here); every other
// session-scoped frame rides the proc its session was created on; anything
// else takes the default resident process.
func (h *Hub) frameProcKeyLocked(head rpcHead) (key, reject string) {
	switch head.Method {
	case "session/new":
		agentType, fb, errMsg := spawnProfile(head)
		if errMsg != "" {
			return "", errMsg
		}
		return procKeyFor(agentType, fb), ""
	case "session/load":
		// A known session stays on the proc that already hosts it; the
		// meta profile only guides loads of sessions the hub lost track
		// of (restart/eviction) — devin keeps sessions agent-side.
		if s := h.sessions[head.Params.SessionID]; s != nil {
			return s.procKey, ""
		}
		agentType, fb, errMsg := spawnProfile(head)
		if errMsg != "" {
			return "", errMsg
		}
		return procKeyFor(agentType, fb), ""
	}
	if sid := head.Params.SessionID; sid != "" {
		if s := h.sessions[sid]; s != nil {
			return s.procKey, ""
		}
	}
	return "", ""
}

// ---------------------------------------------------------------- proc ---

// ensureProcFor returns the live process for a spawn profile, spawning it
// on first demand or after a death. Lazy spawn keeps the bridge — and the
// test suite — hermetic until a client actually needs devin.
func (h *Hub) ensureProcFor(key string) *devinProc {
	h.mu.Lock()
	defer h.mu.Unlock()
	if p := h.procs[key]; p != nil && p.alive.Load() {
		return p
	}
	agentType, refusalFallback := parseProcKey(key)
	p := &devinProc{
		hub: h, key: key,
		agentType: agentType, refusalFallback: refusalFallback,
		ready: make(chan struct{}),
	}
	p.alive.Store(true)
	h.procs[key] = p
	go p.run()
	return p
}

// ensureProc is the default resident process — the cold-start path for
// session/list and every frame carrying no spawn profile.
func (h *Hub) ensureProc() *devinProc { return h.ensureProcFor("") }

func (p *devinProc) readyClosed() bool {
	select {
	case <-p.ready:
		return true
	default:
		return false
	}
}

// isReady reports whether initialize+authenticate finished successfully.
func (p *devinProc) isReady() bool {
	return p.readyClosed() && p.alive.Load() && p.initErr == nil
}

func (p *devinProc) writeLine(b []byte) error {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	if !p.alive.Load() {
		return errors.New("devin process is down")
	}
	_, err := p.stdin.Write(append(b, '\n'))
	return err
}

// run spawns `devin acp`, then does the gateway's own initialize +
// authenticate so clients get cached answers instead of another handshake.
func (p *devinProc) run() {
	args := []string{"acp"}
	if *model != "" {
		args = append(args, "--model", *model)
	}
	if p.agentType != "" {
		args = append(args, "--agent-type", p.agentType)
	}
	cmd := exec.Command(*devinBin, args...)
	cmd.Dir = *defaultDir
	if p.refusalFallback != "" {
		// The refusal fallback reaches `devin acp` through the environment —
		// the top-level CLI forwards --refusal-fallback to its acp child the
		// same way (devin-strings.txt).
		cmd.Env = append(os.Environ(), "DEVIN_REFUSAL_FALLBACK="+p.refusalFallback)
	}
	// stdout/stderr are parent's own os.Pipe pairs handed to the child as
	// *os.File — with StdoutPipe/cmd.Stderr-as-Writer, Wait would block on
	// Go's copying goroutines, which grandchildren inheriting the handles
	// (npx, MCP servers — the runDevinOutput lesson) hold open long after
	// devin itself died, wedging procDied and s.running with them. Direct
	// files make Wait return at process exit; the read ends are ours to
	// drain and close (T2.1).
	stdoutR, stdoutW, err := os.Pipe()
	if err != nil {
		p.failInit(fmt.Errorf("stdout pipe: %w", err))
		return
	}
	stderrR, stderrW, err := os.Pipe()
	if err != nil {
		stdoutR.Close()
		stdoutW.Close()
		p.failInit(fmt.Errorf("stderr pipe: %w", err))
		return
	}
	cmd.Stdout = stdoutW
	cmd.Stderr = stderrW
	stdin, err := cmd.StdinPipe()
	if err != nil {
		stdoutR.Close()
		stdoutW.Close()
		stderrR.Close()
		stderrW.Close()
		p.failInit(fmt.Errorf("stdin pipe: %w", err))
		return
	}
	if err := cmd.Start(); err != nil {
		stdoutR.Close()
		stdoutW.Close()
		stderrR.Close()
		stderrW.Close()
		p.failInit(fmt.Errorf("start %s acp: %w", *devinBin, err))
		return
	}
	// The parent's write ends close immediately after Start — EOF on the
	// read ends then means the child (and every inheriting grandchild) is
	// done writing.
	stdoutW.Close()
	stderrW.Close()
	p.hub.mu.Lock()
	p.cmd, p.stdin, p.pid = cmd, stdin, cmd.Process.Pid
	p.hub.mu.Unlock()
	if p.key == "" {
		log.Printf("[%d] devin acp started (resident)", p.pid)
	} else {
		log.Printf("[%d] devin acp started (agentType=%q refusalFallback=%q)",
			p.pid, p.agentType, p.refusalFallback)
	}
	readDone := make(chan struct{})
	go p.readLoop(stdoutR, readDone)
	go func() {
		_, _ = io.Copy(&stderrLogger{}, stderrR)
	}()
	go p.watch(cmd, readDone, stdoutR, stderrR)

	if _, err := p.hub.callDevin(p, initReadyTimeout, "initialize", gatewayInitParams()); err != nil {
		p.failInit(fmt.Errorf("gateway initialize: %w", err))
		return
	}
	// authenticate: devin treats the ACP host as the only credential
	// source, so the gateway injects the same api key the old per-conn
	// relay did. Failure is NOT fatal — session/list etc. work unauthed and
	// a client `authenticate` is forwarded for the browser-login fallback.
	var initRes struct {
		AuthMethods []json.RawMessage `json:"authMethods"`
	}
	_ = json.Unmarshal(p.initResult, &initRes)
	apiKey := devinCredentialsKey()
	switch {
	case len(initRes.AuthMethods) == 0:
		p.authed = true
	case apiKey == "":
		log.Printf("[%d] no windsurf_api_key/credentials; leaving process unauthenticated (clients may authenticate)", p.pid)
	default:
		if _, err := p.hub.callDevin(p, initReadyTimeout, "authenticate", map[string]any{
			"methodId": "devin-browser",
			"_meta":    map[string]any{"api_key": apiKey},
		}); err != nil {
			log.Printf("[%d] gateway authenticate failed: %v (clients may retry via browser login)", p.pid, err)
		} else {
			p.authed = true
			log.Printf("[%d] devin auth injected", p.pid)
		}
	}
	p.markReady()
}

// gatewayInitParams mirrors the app's initialize params: declaring the full
// client-capability set inside clientCapabilities._meta is what makes devin
// echo its complete agentCapabilities._meta (probe: acptest/probe-logs/
// 01-init-all.log), and fs/terminal stay false so the agent never routes
// requests the app can't answer.
func gatewayInitParams() map[string]any {
	return map[string]any{
		"protocolVersion": 1,
		"clientCapabilities": map[string]any{
			"fs":          map[string]any{"readTextFile": false, "writeTextFile": false},
			"terminal":    false,
			"elicitation": map[string]any{},
			"_meta": map[string]any{
				"cognition.ai/revert":             true,
				"cognition.ai/multiRootWorkspace": true,
				"cognition.ai/subagentSupport":    true,
				"cognition.ai/sessionRename":      true,
				"cognition.ai/sessionShare":       true,
				// M9.1: full-text `session/list`
				// (`content_search` + excerpts).
				"cognition.ai/sessionListContentSearch": true,
				// A7.6: lifecycle notifications for shell-manager terminals,
				// user `!` shell commands, and secret asks/sends.
				"cognition.ai/terminalLifecycle": true,
				"cognition.ai/userShellCommand":  true,
				"cognition.ai/secretSend":        true,
			},
		},
		"clientInfo": map[string]any{"name": "devingo-bridge", "version": gatewayVersion},
		"_meta":      map[string]any{"cognition.ai/revert": true},
	}
}

// markReady flips the process live and drains the frame queue in order.
// draining keeps later arrivals queueing behind the backlog — they can
// only bypass once it's fully dispatched (enqueue's paired check).
func (p *devinProc) markReady() {
	h := p.hub
	h.mu.Lock()
	p.setReadyLocked(nil)
	p.draining = true
	h.mu.Unlock()
	for {
		h.mu.Lock()
		ops := p.queue
		p.queue = nil
		if len(ops) == 0 {
			p.draining = false
			h.mu.Unlock()
			return
		}
		h.mu.Unlock()
		for _, op := range ops {
			h.dispatchReady(p, op.client, op.data, op.head)
		}
	}
}

// setReadyLocked closes the ready channel exactly once — every closer
// (markReady, failInit, procDied) goes through here under hub.mu.
func (p *devinProc) setReadyLocked(err error) {
	if p.readyClosed() {
		return
	}
	p.initErr = err
	close(p.ready)
}

func (p *devinProc) failInit(err error) {
	log.Printf("devin acp init failed: %v", err)
	p.hub.mu.Lock()
	p.setReadyLocked(err)
	p.hub.mu.Unlock()
	if p.cmd != nil {
		killProcessTree(p.cmd)
	}
	p.hub.procDied(p, err)
}

// maxDevinLine bounds one NDJSON line off devin's stdout. Frames are
// small by design (chunks stream), but a wedged or hostile process could
// otherwise grow one "line" until the bridge OOMs; oversized lines are
// dropped whole and logged.
const maxDevinLine = 32 << 20

func (p *devinProc) readLoop(stdout io.Reader, done chan<- struct{}) {
	defer close(done)
	br := bufio.NewReaderSize(stdout, 1<<20)
	var line []byte
	oversized := false
	for {
		frag, err := br.ReadSlice('\n')
		if len(frag) > 0 && !oversized {
			if len(line)+len(frag) > maxDevinLine {
				oversized = true
				line = nil
				log.Printf("[%d] devin emitted a line over %dMiB; dropping it", p.pid, maxDevinLine>>20)
			} else {
				line = append(line, frag...)
			}
		}
		if err != bufio.ErrBufferFull {
			// A complete line (or the stream's tail): dispatch it
			// zero-copy — the backing array is abandoned below, never
			// reused, so queued frames can't be overwritten.
			if trimmed := bytes.TrimRight(line, "\r\n"); !oversized && len(trimmed) > 0 {
				p.hub.onDevinLine(p, trimmed)
			}
			line = nil
			oversized = false
			if err != nil {
				return // EOF or a real read error — the watcher reports the exit
			}
		}
	}
}

func (p *devinProc) watch(cmd *exec.Cmd, readDone <-chan struct{}, stdoutR, stderrR *os.File) {
	err := cmd.Wait()
	// stdout's tail must reach clients before the death is announced: the
	// final frames (often the last prompt's real result) can still sit in
	// the pipe when Wait returns. EOF normally lands right behind the
	// exit; grandchildren inheriting the write end can stall it forever,
	// so the drain is bounded — correctness of the death signal wins.
	select {
	case <-readDone:
	case <-time.After(2 * time.Second):
	}
	if err != nil {
		p.hub.procDied(p, fmt.Errorf("devin acp exited: %w", err))
	} else {
		p.hub.procDied(p, errors.New("devin acp exited"))
	}
	// Unblock readers still parked on the pipes — a grandchild may hold
	// the write ends open long after death. Process state is already
	// final; lingering goroutines would only leak.
	stdoutR.Close()
	stderrR.Close()
}

// procDied fails everything parked on the dead process and turns every
// hosted session non-running. Sessions and their journals stay — devin
// persists sessions agent-side, and the resident process respawns lazily on
// the next demand, where session/load re-hosts them.
func (h *Hub) procDied(p *devinProc, cause error) {
	h.mu.Lock()
	if !p.alive.Load() {
		h.mu.Unlock()
		return // already reaped (e.g. failInit raced the watcher)
	}
	p.alive.Store(false)
	if h.procs[p.key] == p {
		delete(h.procs, p.key)
	}
	queued := p.queue
	p.queue = nil
	log.Printf("devin acp process down (pid %d): %v", p.pid, cause)

	loadsToPump := map[*Session]bool{}
	for id, cr := range h.pendingClient {
		if cr.proc != p {
			continue
		}
		delete(h.pendingClient, id)
		if cr.waiter == nil && cr.session != nil {
			// A proc death is the response path for every request it owed:
			// release the exact forward-time bookkeeping once. In particular,
			// an active load must settle as failed before agent_dead is
			// journaled, or the optimistic epoch would remain the journal's
			// permanent state.
			if release := h.releaseFlightLocked(cr); release.loadFinished {
				h.finishSessionLoadLocked(cr.session, false, cr.client)
				loadsToPump[cr.session] = true
			}
		}
		if cr.waiter != nil {
			cr.waiter <- callResult{err: cause}
		} else {
			h.deliverLocked(cr.client, errorFrame(cr.origID, -32000, "devin process died: "+cause.Error()))
		}
	}
	for id, ar := range h.pendingAgent {
		if ar.proc != p {
			continue // lives on a sibling process — still answerable
		}
		delete(h.pendingAgent, id)
		ar.timer.Stop()
		if ar.session != nil {
			delete(ar.session.pending, id)
			h.broadcastJournalLocked(ar.session, resolvedFrame(ar.session.id, ar.id, "agent_died"), nil)
		} else if ar.target != nil {
			// Unscoped requests have no journal to record the
			// resolution — tell the routed client directly.
			h.deliverLocked(ar.target, resolvedFrame("", ar.id, "agent_died"))
		}
	}
	p.setReadyLocked(cause) // no-op when ready already closed
	for _, s := range h.sessions {
		if s.procKey != p.key {
			continue // hosted on a sibling process — unaffected
		}
		s.inflight = 0
		s.loaders = map[*Client]int{}
		s.lastPrompter = nil // the turn it preferred died with the proc
		s.stopStallTimerLocked()
		if s.running > 0 {
			s.running = 0
			s.turnStartedAt = 0
			h.broadcastTurnStateLocked(s)
		}
		h.broadcastJournalLocked(s, markerFrame("_devingo/agent_dead",
			map[string]any{"sessionId": s.id, "reason": cause.Error()}), nil)
		s.maybeArmIdleLocked(h)
	}
	h.mu.Unlock()

	// Queued-but-never-dispatched ops get a plain error, not a requeue —
	// blindly replaying them onto a fresh process could double-fire prompts.
	for _, op := range queued {
		if len(op.head.ID) > 0 {
			h.deliver(op.client, errorFrame(op.head.ID, -32000,
				"devin process restarting: "+cause.Error()))
		}
	}
	// Queued loads belong to the dead process epoch too: drain them in FIFO
	// order as immediate failures rather than replaying a possibly stale load
	// onto whatever replacement process appears later.
	for s := range loadsToPump {
		h.pumpSessionLoadQueue(s)
	}
}

// ------------------------------------------------------------ dispatch ---

// handleFrame is the client read loop's entry point. data is only borrowed
// for the duration of the call.
func (h *Hub) handleFrame(c *Client, data []byte) {
	head, ok := rpcParse(data)
	if !ok {
		// Never forward a malformed frame: devin would drop it while any
		// request it appeared to carry stays registered forever.
		log.Printf("client %s sent malformed frame; dropped: %s", c.idStr(), truncStr(string(data), 120))
		return
	}
	h.dispatchFrame(c, data, head)
}

func (h *Hub) dispatchFrame(c *Client, data []byte, head rpcHead) {
	if head.Method == "" {
		// A response can only be answering an agent->client request.
		if len(head.ID) > 0 {
			h.clientResponse(c, data, head)
		}
		return
	}
	if strings.HasPrefix(head.Method, "_devingo/") {
		h.devingoMethod(c, data, head)
		return
	}
	p := h.procReady(c, data, head)
	if p == nil {
		return // queued until ready (or drained)
	}
	h.dispatchReady(p, c, data, head)
}

// dispatchReady handles a frame against a ready-closed process: cached
// initialize, ack-or-forward authenticate, forward everything else.
func (h *Hub) dispatchReady(p *devinProc, c *Client, data []byte, head rpcHead) {
	// initErr is written under hub.mu before ready closes; callers only
	// reach here after observing readyClosed() (or inside markReady's own
	// drain), which happens-after that write — no lock needed.
	if p.initErr != nil {
		if len(head.ID) > 0 {
			h.deliver(c, errorFrame(head.ID, -32000, "devin unavailable: "+p.initErr.Error()))
		}
		return
	}
	switch head.Method {
	case "initialize":
		// A notification-shaped initialize gets no reply — answering
		// anyway would emit a spurious {"id":null} response.
		if len(head.ID) > 0 {
			h.deliver(c, resultFrame(head.ID, p.initResult))
		}
	case "authenticate":
		h.mu.Lock()
		authed := p.authed
		h.mu.Unlock()
		if authed {
			// The resident process is already authenticated; ack instead
			// of dragging the client through a browser login.
			if len(head.ID) > 0 {
				h.deliver(c, resultFrame(head.ID, json.RawMessage(`{}`)))
			}
		} else {
			h.forwardToDevin(c, p, head, data) // browser-login fallback
		}
		// A client login should unlock every live proc, not just the
		// resident one — a profiled proc spawned before the login has no
		// path to it otherwise (W8.3 review I1).
		h.fanAuthenticate(p, head, data)
		return
	default:
		h.forwardToDevin(c, p, head, data)
	}
}

// procReady resolves the process for a devin-bound frame — the resident
// default, or the per-profile process the frame's spawn profile routes to
// (W8.3). It returns the process once ready has closed AND the post-ready
// drain has flushed (initErr tells how init went), nil when the frame was
// queued behind the handshake/backlog or an error was delivered after
// back-to-back dead processes.
func (h *Hub) procReady(c *Client, data []byte, head rpcHead) *devinProc {
	h.mu.Lock()
	key, reject := h.frameProcKeyLocked(head)
	h.mu.Unlock()
	if reject != "" {
		if len(head.ID) > 0 {
			h.deliver(c, errorFrame(head.ID, -32602, reject))
		}
		return nil
	}
	for attempts := 0; attempts < 2; attempts++ {
		p := h.ensureProcFor(key)
		h.mu.Lock()
		if !p.alive.Load() {
			h.mu.Unlock()
			continue // died between ensureProc and the check — retry on a fresh one
		}
		// readyClosed alone is not dispatchable: while markReady is still
		// draining, a direct dispatch would let this frame overtake ops
		// already queued for devin's stdin. The drain loop picks up
		// anything appended here under the same lock.
		if p.readyClosed() && !p.draining {
			h.mu.Unlock()
			return p
		}
		p.queue = append(p.queue, queuedOp{
			client: c, head: head,
			data: append([]byte(nil), data...), // private copy — conn buffers are reused
		})
		h.mu.Unlock()
		return nil
	}
	// Two processes died mid-check; the binary is probably missing.
	if len(head.ID) > 0 {
		h.deliver(c, errorFrame(head.ID, -32000, "devin process unavailable"))
	}
	return nil
}

// fanAuthenticate sends a silent copy of a client-driven authenticate to
// every OTHER live proc that is still unauthed — a profiled proc spawned
// before the client logged in has no other way to receive the
// browser-login fallback (W8.3 review I1). Each proc's devin validates
// the credential independently; the client is answered by the resident
// proc's own forward. fan-marked responses only flip proc.authed.
func (h *Hub) fanAuthenticate(src *devinProc, head rpcHead, data []byte) {
	if len(head.ID) == 0 {
		return
	}
	h.mu.Lock()
	var fans []int64
	procs := map[int64]*devinProc{}
	for _, q := range h.procs {
		if q == src || !q.alive.Load() || !q.readyClosed() || q.authed {
			continue
		}
		h.nextID++
		fans = append(fans, h.nextID)
		procs[h.nextID] = q
		h.pendingClient[h.nextID] = &clientReq{proc: q, method: head.Method, fan: true}
	}
	h.mu.Unlock()
	for _, id := range fans {
		if err := procs[id].writeLine(rewriteID(data, rawInt(id))); err != nil {
			h.mu.Lock()
			delete(h.pendingClient, id)
			h.mu.Unlock()
		}
	}
}

// flightRelease is the once-only undo of the session bookkeeping claimed
// when a client request was forwarded. promptEnded marks a running 1→0 edge;
// loadFinished marks the end of the serialized session/load window.
type flightRelease struct {
	released     bool
	promptEnded  bool
	wasLoader    bool
	loadFinished bool
}

// releaseFlightLocked settles cr's session bookkeeping exactly once. The
// pendingClient map cannot express ownership by itself: procDied can settle
// an entry while the forwarding goroutine is still inside writeLine and will
// later observe the write failure. cr.owner stays stable when removeClient
// clears cr.client, so loader/lastPrompter bookkeeping unpairs correctly.
// Caller holds h.mu.
func (h *Hub) releaseFlightLocked(cr *clientReq) flightRelease {
	s := cr.session
	if s == nil || cr.flightReleased {
		return flightRelease{}
	}
	cr.flightReleased = true
	if cr.loadTimer != nil {
		cr.loadTimer.Stop()
		cr.loadTimer = nil
	}
	out := flightRelease{released: true}
	s.inflight--
	if cr.promptCounted {
		s.running--
		if s.lastPrompter == cr.owner {
			s.lastPrompter = nil
		}
		if s.running == 0 {
			s.turnStartedAt = 0
			s.stopStallTimerLocked()
			h.broadcastTurnStateLocked(s)
			out.promptEnded = true
		}
	}
	if cr.method == "session/load" {
		if s.loadActive {
			s.loadActive = false
			out.loadFinished = true
		}
		if cr.owner != nil && s.loaders[cr.owner] > 0 {
			out.wasLoader = true
			s.loaders[cr.owner]--
			if s.loaders[cr.owner] == 0 {
				delete(s.loaders, cr.owner)
			}
		}
	}
	return out
}

// finishSessionLoadLocked settles the optimistic journal epoch and tells
// non-loader subscribers to re-attach. Failure restores the pre-load epoch;
// success commits it. The marker is journaled either way because genuinely
// new traffic may have been withheld from subscribers during the load window.
// Caller holds h.mu.
func (h *Hub) finishSessionLoadLocked(s *Session, success bool, except *Client) {
	resetCommitted := s.finishLoadResetLocked(success)
	params := map[string]any{"sessionId": s.id, "epoch": s.epoch}
	if resetCommitted {
		params["reset"] = true
	}
	h.broadcastJournalLocked(s, markerFrame("_devingo/session_resync", params), except)
}

// queueSessionLoadLocked serializes session/load per session. A second load
// must not enter devin while the first replay is streaming: both replays are
// the same canonical history, and interleaving them would append it twice to
// the journal (and to each loader's transcript). Caller holds h.mu.
func (h *Hub) queueSessionLoadLocked(c *Client, head rpcHead, data []byte) bool {
	if head.Method != "session/load" {
		return false
	}
	s := h.sessions[head.Params.SessionID]
	if s == nil || (!s.loadActive && len(s.loadQueue) == 0) {
		return false
	}
	s.loadQueue = append(s.loadQueue, queuedSessionLoad{
		client: c,
		data:   append([]byte(nil), data...),
		head:   head,
	})
	return true
}

// prepareClientRequestLocked registers one devin-bound request and applies
// its forward-time session bookkeeping. The write itself must happen after
// h.mu is released; writeClientRequest owns the failure settlement.
func (h *Hub) prepareClientRequestLocked(
	c *Client,
	p *devinProc,
	head rpcHead,
	data []byte,
) (int64, *clientReq, []byte) {
	internal := h.nextID + 1
	h.nextID = internal
	cr := &clientReq{
		proc: p, client: c, owner: c,
		origID: head.ID, method: head.Method,
		sid: head.Params.SessionID, cwd: head.Params.Cwd,
	}
	h.pendingClient[internal] = cr
	if cr.sid != "" {
		s := h.getSessionLocked(cr.sid, p.key)
		cr.session = s
		s.inflight++
		// Any in-flight session-scoped request — not just prompt — keeps
		// the session alive: disarm an armed idle timer for the flight's
		// duration (the response re-arms via maybeArmIdleLocked).
		s.cancelIdleLocked()
		switch head.Method {
		case "session/prompt":
			// `!` user-shell commands ride session/prompt but run in the
			// shell, not as a turn: they keep no running count and emit no
			// turn broadcast — a long `!` flight would otherwise wedge
			// every client's prompt queue behind it.
			if !userShellPrompt(head) {
				cr.promptCounted = true
				s.running++
				s.lastPrompter = c
				s.armStallLocked(h)
				if s.running == 1 {
					s.turnStartedAt = time.Now().UnixMilli()
					h.broadcastTurnStateLocked(s)
				}
			}
		case "session/load":
			s.loadActive = true
			s.loaders[c]++
			cr.loadTimer = time.AfterFunc(loadWatchdogTTL, func() {
				h.loadWatchdog(internal, cr)
			})
			// Re-loads are transactional while their replay streams: success
			// commits the optimistic fresh epoch, failure rolls it back here.
			// A first load of an empty journal needs no transaction and must not
			// claim a reset when it succeeds.
			if len(s.journal) > 0 {
				s.loadSnapshot = &journalSnapshot{
					journal:    append([]journalEntry(nil), s.journal...),
					jBytes:     s.jBytes,
					nextSeq:    s.nextSeq,
					epoch:      s.epoch,
					epochStart: s.epochStart,
				}
				// Re-load of an already-journaled session: devin's replay
				// IS the same history — appending it would double every
				// transcript. Optimistically clear the journal so the replay
				// becomes the new canonical epoch (T2.4).
				s.journal = nil
				s.jBytes = 0
				s.epoch++
				s.epochStart = s.nextSeq
			}
		}
	}
	return internal, cr, rewriteID(data, rawInt(internal))
}

// writeClientRequest writes a prepared request and settles it when the write
// itself fails. Ownership is the pendingClient entry: once procDied has taken
// it, the process-died error is the one settlement and this late write error
// must not release the counters a second time.
func (h *Hub) writeClientRequest(internal int64, cr *clientReq, wire []byte) {
	if err := cr.proc.writeLine(wire); err != nil {
		var pump *Session
		h.mu.Lock()
		if h.pendingClient[internal] != cr {
			h.mu.Unlock()
			return
		}
		delete(h.pendingClient, internal)
		release := h.releaseFlightLocked(cr)
		if release.loadFinished {
			h.finishSessionLoadLocked(cr.session, false, cr.client)
			pump = cr.session
		}
		if cr.session != nil {
			// Whatever state the request claimed is rolled back above; a
			// lazily-created session (foreign sid) must not leak unarmed.
			cr.session.maybeArmIdleLocked(h)
		}
		h.mu.Unlock()
		h.deliver(cr.client, errorFrame(cr.origID, -32000, "write to devin: "+err.Error()))
		if pump != nil {
			h.pumpSessionLoadQueue(pump)
		}
	}
}

// loadWatchdog is the conservative recovery path for a devin process that is
// still alive but never finishes session/load. It must not settle the request
// locally: the wedged process could keep streaming replay afterwards and
// pollute the journal. Killing the process lets the ordinary procDied path
// settle the active load, roll back its transaction and pump the queue exactly
// once. The pending-entry check also distinguishes this still-open load from a
// timer that raced its normal response.
func (h *Hub) loadWatchdog(internal int64, cr *clientReq) {
	h.mu.Lock()
	if h.pendingClient[internal] != cr || cr.session == nil ||
		!cr.session.loadActive || cr.flightReleased {
		h.mu.Unlock()
		return
	}
	p := cr.proc
	cmd := p.cmd
	sid := cr.session.id
	pid := p.pid
	h.mu.Unlock()

	log.Printf("session %s: session/load id %d unanswered for %s; killing wedged devin process (pid %d)",
		sid, internal, loadWatchdogTTL, pid)
	go killProcessTree(cmd)
}

// pumpSessionLoadQueue starts the oldest waiting load once the session's
// active load has fully settled. The queue stays non-empty until the next
// load is registered, so a concurrent third load cannot overtake it in the
// gap before this function reacquires h.mu.
func (h *Hub) pumpSessionLoadQueue(s *Session) {
	for {
		h.mu.Lock()
		if s.loadActive || len(s.loadQueue) == 0 {
			h.mu.Unlock()
			return
		}
		q := s.loadQueue[0]
		s.loadQueue[0] = queuedSessionLoad{}
		s.loadQueue = s.loadQueue[1:]
		if q.client == nil || q.client.dead {
			h.mu.Unlock()
			continue
		}
		p := h.procs[s.procKey]
		if p == nil || !p.isReady() {
			h.mu.Unlock()
			h.deliver(q.client, errorFrame(q.head.ID, -32000, "devin process unavailable"))
			continue
		}
		internal, cr, wire := h.prepareClientRequestLocked(q.client, p, q.head, q.data)
		h.mu.Unlock()
		h.writeClientRequest(internal, cr, wire)
		return
	}
}

// forwardToDevin rewrites the request id onto the internal sequence,
// registers it for the response, applies session bookkeeping and writes it.
// Client notifications (no id) get no response — they forward verbatim.
func (h *Hub) forwardToDevin(c *Client, p *devinProc, head rpcHead, data []byte) {
	if len(head.ID) == 0 {
		if err := p.writeLine(data); err != nil {
			log.Printf("forward notification %s: %v", head.Method, err)
		}
		return
	}
	h.mu.Lock()
	if h.queueSessionLoadLocked(c, head, data) {
		h.mu.Unlock()
		return
	}
	internal, cr, wire := h.prepareClientRequestLocked(c, p, head, data)
	h.mu.Unlock()
	h.writeClientRequest(internal, cr, wire)
}

// clientResponse answers a pending agent->client request; first reply wins.
func (h *Hub) clientResponse(c *Client, data []byte, head rpcHead) {
	n, ok := parseInternalID(head.ID)
	if !ok {
		return
	}
	h.mu.Lock()
	ar := h.pendingAgent[n]
	if ar != nil {
		switch {
		case ar.session != nil && !ar.session.subs[c] && ar.session.loaders[c] == 0:
			// Internal ids are sequential and guessable: a client outside
			// the session's audience (subscribers + loaders — the same
			// pool agentReqTargetsLocked routes to) must not resolve the
			// request or consume it from the real audience.
			log.Printf("client %s answered foreign session request %d; dropped", c.idStr(), n)
			ar = nil
		case ar.session == nil && ar.target != nil && ar.target != c:
			// Unscoped requests route to exactly one client; only it may
			// answer.
			log.Printf("client %s answered unscoped request %d routed to another client; dropped", c.idStr(), n)
			ar = nil
		}
	}
	if ar != nil {
		delete(h.pendingAgent, n)
		if ar.session != nil {
			delete(ar.session.pending, n)
		}
		ar.timer.Stop()
	}
	h.mu.Unlock()
	if ar == nil {
		return // already resolved, timed out, or not this client's to answer
	}
	h.forwardResponseToDevin(ar, rewriteID(data, ar.devinID))
	if ar.session == nil {
		return
	}
	h.mu.Lock()
	h.broadcastJournalLocked(ar.session, resolvedFrame(ar.session.id, ar.id, responseOutcome(data)), c)
	ar.session.maybeArmIdleLocked(h)
	h.mu.Unlock()
}

// responseOutcome extracts result.outcome.outcome from a permission answer
// (falls back to "answered"/"error").
func responseOutcome(data []byte) string {
	var f struct {
		Result struct {
			Outcome struct {
				Outcome string `json:"outcome"`
			} `json:"outcome"`
		} `json:"result"`
		Error json.RawMessage `json:"error"`
	}
	if json.Unmarshal(data, &f) != nil {
		return "answered"
	}
	if len(f.Error) > 0 && string(f.Error) != "null" {
		return "error"
	}
	if f.Result.Outcome.Outcome != "" {
		return f.Result.Outcome.Outcome
	}
	return "answered"
}

func (h *Hub) forwardResponseToDevin(ar *agentReq, wire []byte) {
	p := ar.proc
	if p == nil || !p.alive.Load() {
		return
	}
	if err := p.writeLine(wire); err != nil {
		log.Printf("forward response for agent req %d: %v", ar.id, err)
	}
}

// ------------------------------------------------------- devin -> hub ----

func (h *Hub) onDevinLine(p *devinProc, line []byte) {
	head, ok := rpcParse(line)
	if !ok {
		log.Printf("devin emitted malformed frame; dropped: %s", truncStr(string(line), 120))
		return
	}
	if head.Method == "" {
		if len(head.ID) > 0 {
			h.devinResponse(p, line, head)
		}
		return
	}
	if len(head.ID) > 0 {
		h.devinRequest(p, line, head)
		return
	}
	h.devinNotification(p, line, head)
}

// devinResponse routes a response back to the requesting client (or the
// gateway's internal caller), restoring the original id and journaling
// session-scoped results.
func (h *Hub) devinResponse(p *devinProc, line []byte, head rpcHead) {
	n, ok := parseInternalID(head.ID)
	if !ok {
		log.Printf("devin response with foreign id %s dropped", truncStr(string(head.ID), 60))
		return
	}
	h.mu.Lock()
	cr := h.pendingClient[n]
	if cr != nil && cr.proc != p {
		h.mu.Unlock()
		log.Printf("devin pid %d answered client id %d owned by pid %d; dropped",
			p.pid, n, cr.proc.pid)
		return
	}
	delete(h.pendingClient, n)
	h.mu.Unlock()
	if cr == nil {
		// Matched nothing pending: the requester gave up, the gateway's
		// own call timed out, or the stall watchdog already synthesized
		// the failure — this response is too late either way.
		log.Printf("devin pid %d response id %d matched no pending request; dropped (late or superseded)", p.pid, n)
		return
	}
	if cr.waiter != nil {
		cr.waiter <- callResult{frame: append([]byte(nil), line...)}
		return
	}
	if cr.fan {
		if len(head.Error) == 0 || string(head.Error) == "null" {
			h.mu.Lock()
			cr.proc.authed = true
			h.mu.Unlock()
		}
		return
	}

	failed := len(head.Error) > 0 && string(head.Error) != "null"
	sid := cr.sid
	if cr.method == "session/new" && !failed {
		var res struct {
			SessionID string `json:"sessionId"`
		}
		_ = json.Unmarshal(head.Result, &res)
		sid = res.SessionID
	}

	raw := rewriteID(line, cr.origID) // frame as the client should see it
	h.mu.Lock()
	var pumpLoad *Session
	defer func() {
		h.mu.Unlock()
		// The next queued load only starts after this response (and its
		// resync marker) are fully journaled; until then the queue itself
		// blocks newer loads from overtaking it.
		if pumpLoad != nil {
			h.pumpSessionLoadQueue(pumpLoad)
		}
	}()
	// A client-driven authenticate that succeeded upgrades the whole
	// process — subsequent client authenticates get the fast ack.
	if cr.method == "authenticate" && !failed {
		cr.proc.authed = true
	}
	var s *Session
	if cr.method == "session/new" && !failed && sid != "" {
		s = h.getSessionLocked(sid, cr.proc.key) // the session's id only exists now
	} else if sid != "" {
		s = h.sessions[sid]
	}
	if failed {
		// A failed request on a profiled proc may leave it with nothing to
		// host (e.g. session/new rejected) — reap it if it is idle.
		h.maybeReapProcLocked(cr.proc.key)
	}
	// Bookkeeping pairs with the forward-time increments on the session
	// object that was marked — h.sessions[sid] may be a different (or
	// gone) session after a delete+lazy-recreate edge.
	var release flightRelease
	if cr.session != nil {
		release = h.releaseFlightLocked(cr)
		cr.session.lastDevinActivity = time.Now()
		// Offline push: a turn that just ended with no live audience
		// still reaches the user. s == cr.session confines this to the
		// still-hosted session (a deleted mid-turn one drops out).
		if release.promptEnded && s == cr.session && !s.hasAudienceLocked() {
			bridgePush.notify("任务完成", false)
		}
	}
	if s == nil {
		h.deliverLocked(cr.client, raw)
		return
	}
	switch cr.method {
	case "session/new":
		if !failed {
			h.subscribeLocked(cr.client, s)
			if cr.cwd != "" {
				s.cwd = cr.cwd
			}
			s.lastInfo = append(json.RawMessage(nil), head.Result...)
		}
	case "session/load":
		if !failed {
			if release.wasLoader {
				// loaders still holds only a live, non-detached audience — a
				// client removed from it mid-load forfeited the subscription.
				h.subscribeLocked(cr.client, s)
			}
			if cr.cwd != "" {
				s.cwd = cr.cwd
			}
			s.lastInfo = append(json.RawMessage(nil), head.Result...)
		}
		if release.loadFinished {
			// Failed loads roll the optimistic epoch back before the resync
			// marker and this response are journaled: old history stays exactly
			// attachable. A successful reset commits; only then reset:true is
			// emitted (T2.4).
			h.finishSessionLoadLocked(cr.session, !failed, cr.client)
			pumpLoad = cr.session
			if !failed {
				// The loader is now subscribed with a rebuilt transcript:
				// re-deliver still-open agent requests so permission/
				// elicitation cards survive the reload. Same id-keyed
				// re-delivery contract as attach (no _seq); the client
				// dedupes copies it already shows.
				for _, ar := range s.pending {
					h.deliverLocked(cr.client, ar.frame)
				}
			}
		}
	case "session/delete":
		if !failed {
			// Other subscribers learn the session went away — symmetric
			// with session_resync/agent_dead so they can drop local state.
			h.broadcastJournalLocked(s, markerFrame("_devingo/session_deleted",
				map[string]any{"sessionId": s.id}), cr.client)
			h.dropSessionLocked(s, false) // devin already deleted it
			s = nil
		}
	case "session/set_config_option", "session/set_mode", "session/set_model":
		if !failed {
			var patch sessionConfigPatch
			if json.Unmarshal(head.Result, &patch) == nil {
				s.syncConfigLocked(patch)
			}
		}
	}
	if s == nil {
		h.deliverLocked(cr.client, raw)
		return
	}
	entry := h.appendLocked(s, jResp, raw, cr.method)
	h.deliverLocked(cr.client, entry.seqed)
	// Other subscribers learn the turn state changed via the wrapped copy.
	if len(entry.wrapped) > 0 {
		for sub := range s.subs {
			if sub != cr.client {
				h.deliverLocked(sub, entry.wrapped)
			}
		}
	}
	s.maybeArmIdleLocked(h)
}

// devinRequest handles an agent->client request: its id is rewritten onto
// the internal sequence (agent ids could collide with ours), it is journaled
// when session-scoped, then routed — user-answer requests (permissions,
// elicitations, secret asks) broadcast to every subscriber (first reply
// wins), other request kinds go to a single client.
func (h *Hub) devinRequest(p *devinProc, line []byte, head rpcHead) {
	sid := head.Params.SessionID
	h.mu.Lock()
	if !p.alive.Load() {
		// Buffered stdout can still feed lines after procDied ran; a
		// request registered now would never resolve — nobody is left to
		// answer it and its timer/journal would leak onto a corpse.
		// (Notifications keep flowing; they're harmless last words.)
		h.mu.Unlock()
		return
	}
	internal := h.nextID + 1
	h.nextID = internal
	ar := &agentReq{
		id:      internal,
		proc:    p,
		devinID: append(json.RawMessage(nil), head.ID...),
	}
	h.pendingAgent[internal] = ar
	wire := rewriteID(line, rawInt(internal))
	ar.frame = append(json.RawMessage(nil), wire...)

	var s *Session
	var targets []*Client
	var reqEntry journalEntry
	if sid != "" {
		s = h.getSessionLocked(sid, p.key)
		s.lastDevinActivity = time.Now()
		ar.session = s
		s.pending[internal] = ar
		reqEntry = h.appendLocked(s, jReq, wire, "")
		ar.seq = reqEntry.seq
		targets = h.agentReqTargetsLocked(s, head.Method)
	} else {
		// Unscoped: routed to exactly one answerer. Map iteration order
		// is random, so pick deterministically instead — a session's
		// lastPrompter first (the interactive user is the right one to
		// ask), then the most recently connected client.
		prompters := map[*Client]bool{}
		for _, s := range h.sessions {
			if s.lastPrompter != nil && !s.lastPrompter.dead {
				prompters[s.lastPrompter] = true
			}
		}
		var best *Client
		for c := range h.clients {
			if c.dead {
				continue
			}
			if best == nil ||
				(prompters[c] && !prompters[best]) ||
				(prompters[c] == prompters[best] && c.connSeq > best.connSeq) {
				best = c
			}
		}
		if best != nil {
			ar.target = best
			targets = []*Client{best}
		}
	}
	// User-answer requests stay pending across zero subscribers — that's
	// the lockscreen-resume case. permTTL bounds them either way. The
	// timer is armed under the lock so no resolve path can Stop a nil
	// timer; its synthesized cancel matches the answer shape the method
	// expects (devin reads outcome.outcome for permissions, action for
	// elicitations/secret asks).
	ar.timer = time.AfterFunc(*permTTL, func() {
		h.resolveAgentReq(ar, "timeout",
			resultFrameRaw(ar.devinID, timeoutAnswerFor(head.Method)))
	})
	noAnswer := len(targets) == 0 && !needsUserAnswer(head.Method)
	// Offline push: the FIRST user-answer request arriving with no live
	// audience is worth paging the phone for — later ones ride the same
	// ping (len(s.pending)==1 means the request just registered is the
	// only one).
	pushText := ""
	if len(targets) == 0 && (s == nil || len(s.pending) == 1) {
		pushText = pushTextFor(head.Method)
	}
	// Session-scoped requests must leave in the same critical section that
	// journaled them. Releasing the lock first lets an attach squeeze its
	// response+backlog between journal and live delivery, after which the
	// live copy becomes a post-boundary twin and breaks the client's wire
	// ordering invariant.
	if s != nil {
		for _, c := range targets {
			h.deliverLocked(c, reqEntry.seqed)
		}
	}
	h.mu.Unlock()

	if pushText != "" {
		bridgePush.notify(pushText, true)
	}
	if noAnswer {
		// Nothing to hang: nobody can answer fs/terminal-style calls.
		h.resolveAgentReq(ar, "no_client",
			errorFrame(ar.devinID, -32000, "no client connected"))
		return
	}
	if s == nil {
		for _, c := range targets {
			h.deliver(c, wire)
		}
	}
}

// needsUserAnswer classifies agent->client requests only a human can
// answer: permission prompts, elicitation cards (both the final and the
// draft spelling) and secret asks. Unlike fs/terminal calls they must not
// be auto-failed when no client is online — the phone may be locked and
// the answer arrives minutes later; they pend for permTTL, broadcast to
// every subscriber, and re-deliver on attach like permissions.
func needsUserAnswer(method string) bool {
	switch method {
	case "session/request_permission",
		"elicitation/create", "session/elicitation",
		"_cognition.ai/secret/create", "cognition.ai/secret/create":
		return true
	}
	return false
}

// timeoutAnswerFor renders the cancel a permTTL expiry sends back to the
// agent, in the shape that method's real answer would take: permissions
// read result.outcome.outcome, elicitations and secret asks read
// result.action ("cancel"/"decline" — the app's own dismiss answers).
func timeoutAnswerFor(method string) json.RawMessage {
	action := ""
	switch method {
	case "elicitation/create", "session/elicitation":
		action = "cancel"
	case "_cognition.ai/secret/create", "cognition.ai/secret/create":
		action = "decline"
	}
	if action != "" {
		res, _ := json.Marshal(map[string]any{"action": action})
		return res
	}
	res, _ := json.Marshal(map[string]any{
		"outcome": map[string]any{"outcome": "cancelled"},
	})
	return res
}

// pushTextFor is the offline-push text for a user-answer method; "" means
// the method is not worth paging the phone for.
func pushTextFor(method string) string {
	switch method {
	case "session/request_permission":
		return "有新审批"
	case "elicitation/create", "session/elicitation":
		return "Devin 有问题需要你回答"
	case "_cognition.ai/secret/create", "cognition.ai/secret/create":
		return "Devin 需要你提供密钥"
	}
	return ""
}

// agentReqTargetsLocked picks the audience for an agent->client request.
// During a session/load window everything routes to the loader alone (the
// traffic is replay addressed to them).
func (h *Hub) agentReqTargetsLocked(s *Session, method string) []*Client {
	pool := s.audienceLocked()
	if len(pool) == 0 {
		return nil
	}
	if needsUserAnswer(method) {
		// Anyone able to see the card may answer it; first reply wins.
		out := make([]*Client, 0, len(pool))
		for c := range pool {
			if !c.dead {
				out = append(out, c)
			}
		}
		return out
	}
	// Point-to-point request: prefer the session's prompter.
	if s.lastPrompter != nil && pool[s.lastPrompter] && !s.lastPrompter.dead {
		return []*Client{s.lastPrompter}
	}
	for c := range pool {
		if !c.dead {
			return []*Client{c}
		}
	}
	return nil
}

// audienceLocked is THE delivery-pool selection for session traffic:
// during a session/load window the loader owns the pool alone — the
// traffic is replay addressed to them — otherwise it is the subscribers.
// (T2.8: this used to be copy-pasted at three call sites.)
func (s *Session) audienceLocked() map[*Client]bool {
	if s.loadActive {
		// The load window stays closed even when its loader detached or died:
		// replay frames are canonical history, not live traffic for the other
		// subscribers. With no live loader the pool is simply empty.
		pool := make(map[*Client]bool, len(s.loaders))
		for c := range s.loaders {
			pool[c] = true
		}
		return pool
	}
	return s.subs
}

// hasAudienceLocked reports whether any live client can see this session's
// traffic right now — the same pool audienceLocked routes to.
func (s *Session) hasAudienceLocked() bool {
	for c := range s.audienceLocked() {
		if !c.dead {
			return true
		}
	}
	return false
}

// devinNotification journals a session-scoped notification and fans it out;
// unscoped ones broadcast to every client and are not journaled.
func (h *Hub) devinNotification(p *devinProc, line []byte, head rpcHead) {
	sid := head.Params.SessionID
	h.mu.Lock()
	if sid == "" {
		for c := range h.clients {
			h.deliverLocked(c, line)
		}
		h.mu.Unlock()
		return
	}
	s := h.getSessionLocked(sid, p.key)
	s.lastDevinActivity = time.Now()
	entry := h.appendLocked(s, jNotif, line, "")
	// session/update is the hot path of streaming — one per chunk — so
	// the config-sync parse is gated on a cheap substring prefilter;
	// anything else skips the unmarshal entirely.
	if head.Method == "session/update" &&
		(bytes.Contains(line, []byte("config_option_update")) ||
			bytes.Contains(line, []byte("current_mode_update"))) {
		var env struct {
			Params struct {
				Update struct {
					Kind string `json:"sessionUpdate"`
					sessionConfigPatch
				} `json:"update"`
			} `json:"params"`
		}
		if json.Unmarshal(line, &env) == nil &&
			(env.Params.Update.Kind == "config_option_update" ||
				env.Params.Update.Kind == "current_mode_update") {
			s.syncConfigLocked(env.Params.Update.sessionConfigPatch)
		}
	}
	for c := range s.audienceLocked() {
		h.deliverLocked(c, entry.seqed)
	}
	// A lazily-created session (foreign sid) has nobody to keep it alive —
	// arm the idle grace so it doesn't linger forever. For hosted sessions
	// this is a no-op (not idle, or timer already armed).
	s.maybeArmIdleLocked(h)
	h.mu.Unlock()
}

// sessionConfigPatch is the config slice of a session/new|load result —
// re-sent by set_config_option responses and config_option_update
// notifications; current_mode_update carries only the new mode id.
type sessionConfigPatch struct {
	ConfigOptions json.RawMessage `json:"configOptions"`
	CurrentModeID string          `json:"currentModeId"`
}

// syncConfigLocked keeps the attach snapshot's config surface current —
// without it the next _devingo/attach replays the session's creation-time
// mode/model/effort and the client's UI snaps back. configOptions entries
// merge by id (a partial array is as safe as a full re-send); the
// modes/models fields, when the snapshot carries them, win the client's
// mode/model resolution, so their current ids sync from the matching
// option too.
func (s *Session) syncConfigLocked(patch sessionConfigPatch) {
	if len(s.lastInfo) == 0 {
		return
	}
	var info map[string]json.RawMessage
	if json.Unmarshal(s.lastInfo, &info) != nil || info == nil {
		return
	}
	changed := false
	var opts []json.RawMessage
	if len(patch.ConfigOptions) > 0 &&
		json.Unmarshal(patch.ConfigOptions, &opts) == nil {
		var existing []json.RawMessage
		if cur, ok := info["configOptions"]; ok {
			_ = json.Unmarshal(cur, &existing)
		}
		index := map[string]int{}
		for i, o := range existing {
			id, _ := configOptionKind(o)
			index[id] = i
		}
		for _, o := range opts {
			id, _ := configOptionKind(o)
			if i, ok := index[id]; ok && id != "" {
				existing[i] = o
			} else {
				index[id] = len(existing)
				existing = append(existing, o)
			}
		}
		if raw, err := json.Marshal(existing); err == nil {
			info["configOptions"] = raw
			changed = true
		}
		for _, o := range opts {
			var k struct {
				CurrentValue string `json:"currentValue"`
			}
			if json.Unmarshal(o, &k) != nil || k.CurrentValue == "" {
				continue
			}
			id, cat := configOptionKind(o)
			switch {
			case id == "mode" || cat == "mode":
				changed = setCurrentLocked(info, "modes", "currentModeId", k.CurrentValue) || changed
			case id == "model" || cat == "model":
				changed = setCurrentLocked(info, "models", "currentModelId", k.CurrentValue) || changed
			}
		}
	}
	if patch.CurrentModeID != "" {
		changed = setCurrentLocked(info, "modes", "currentModeId", patch.CurrentModeID) || changed
		changed = patchOptionCurrentLocked(info, "mode", patch.CurrentModeID) || changed
	}
	if changed {
		if raw, err := json.Marshal(info); err == nil {
			s.lastInfo = raw
		}
	}
}

// configOptionKind returns a config option entry's id and category.
func configOptionKind(o json.RawMessage) (id, category string) {
	var k struct {
		ID       string `json:"id"`
		Category string `json:"category"`
	}
	_ = json.Unmarshal(o, &k)
	return k.ID, k.Category
}

// setCurrentLocked patches info[field][key] only when info[field] is an
// existing object — creating one would flip the client onto an empty
// modes/models list it previously resolved from configOptions.
func setCurrentLocked(info map[string]json.RawMessage, field, key, value string) bool {
	raw, ok := info[field]
	if !ok {
		return false
	}
	var obj map[string]json.RawMessage
	if json.Unmarshal(raw, &obj) != nil || obj == nil {
		return false
	}
	val, err := json.Marshal(value)
	if err != nil {
		return false
	}
	obj[key] = val
	raw, err = json.Marshal(obj)
	if err != nil {
		return false
	}
	info[field] = raw
	return true
}

// patchOptionCurrentLocked rewrites the currentValue of the configOptions
// entry whose id or category is kind (mode/model/…).
func patchOptionCurrentLocked(info map[string]json.RawMessage, kind, value string) bool {
	raw, ok := info["configOptions"]
	if !ok {
		return false
	}
	var opts []json.RawMessage
	if json.Unmarshal(raw, &opts) != nil {
		return false
	}
	for i, o := range opts {
		id, cat := configOptionKind(o)
		if id != kind && cat != kind {
			continue
		}
		var obj map[string]json.RawMessage
		if json.Unmarshal(o, &obj) != nil || obj == nil {
			return false
		}
		val, err := json.Marshal(value)
		if err != nil {
			return false
		}
		obj["currentValue"] = val
		opts[i], err = json.Marshal(obj)
		if err != nil {
			return false
		}
		raw, err = json.Marshal(opts)
		if err != nil {
			return false
		}
		info["configOptions"] = raw
		return true
	}
	return false
}

// ----------------------------------------------------------- _devingo ----

// devingoMethod serves gateway-private requests. Notifications (no id) are
// dropped — every _devingo/* method is a request.
func (h *Hub) devingoMethod(c *Client, data []byte, head rpcHead) {
	if len(head.ID) == 0 {
		return
	}
	var params struct {
		ClientID      string `json:"clientId"`
		SessionID     string `json:"sessionId"`
		AfterSeq      uint64 `json:"afterSeq"`
		Cwd           string `json:"cwd"`
		ContentSearch string `json:"contentSearch"`
	}
	var raw struct {
		Params json.RawMessage `json:"params"`
	}
	if json.Unmarshal(data, &raw) == nil && len(raw.Params) > 0 {
		_ = json.Unmarshal(raw.Params, &params)
	}
	switch head.Method {
	case "_devingo/hello":
		h.mu.Lock()
		if params.ClientID != "" {
			c.id.Store(params.ClientID)
		}
		clientID := c.idStr()
		h.mu.Unlock()
		res, _ := json.Marshal(map[string]any{
			"clientId": clientID,
			"version":  gatewayVersion,
			"capabilities": map[string]any{
				"attach":             true,
				"sessions":           true,
				"journal":            true,
				"permissionResolved": true,
				"sessionResync":      true,
				"initCached":         true,
				// W8.3: session/new|load accept _meta devingo/agentType +
				// devingo/refusalFallback — a per-profile `devin acp` proc
				// is spawned for them.
				"agentTypes": true,
			},
		})
		h.deliver(c, resultFrameRaw(head.ID, res))
	case "_devingo/sessions":
		h.mu.Lock()
		if c.listBusy {
			// One call at a time per client; only the newest waiter is
			// kept — the result is a fresh snapshot either way, so older
			// queued calls are superseded, not queued behind it. The
			// displaced waiter gets an explicit error: a silent overwrite
			// would leave its request id pending until the app timeout.
			if prev := c.listNext; prev != nil {
				h.deliverLocked(c, errorFrame(prev.id, -32000,
					"superseded by a newer sessions request"))
			}
			c.listNext = &sessionListQuery{
				id:     append(json.RawMessage(nil), head.ID...),
				cwd:    params.Cwd,
				search: params.ContentSearch,
			}
			h.mu.Unlock()
			return
		}
		c.listBusy = true
		h.mu.Unlock()
		go h.devingoSessions(c, head.ID, params.Cwd, params.ContentSearch)
	case "_devingo/attach":
		h.attach(c, head.ID, params.SessionID, params.AfterSeq, params.Cwd)
	case "_devingo/detach":
		h.detach(c, head.ID, params.SessionID)
	default:
		h.deliver(c, errorFrame(head.ID, -32601, "unknown method "+head.Method))
	}
}

// devingoSessions merges devin's session/list with live hub state. It runs
// off the read loop because callDevin blocks on the agent. At most one
// call is in flight per client; a queued next call launches as this one
// finishes. A non-empty search is forwarded as session/list's
// content_search (M9.1 full-text matching — the reply then carries
// per-session message excerpts).
func (h *Hub) devingoSessions(c *Client, id json.RawMessage, cwd, search string) {
	defer func() {
		h.mu.Lock()
		next := c.listNext
		c.listNext = nil
		if c.dead {
			next = nil
		}
		c.listBusy = next != nil
		h.mu.Unlock()
		if next != nil {
			go h.devingoSessions(c, next.id, next.cwd, next.search)
		}
	}()
	result, err := h.callSessionList(cwd, search)
	if err != nil {
		h.deliver(c, errorFrame(id, -32000, "session/list: "+err.Error()))
		return
	}
	var parsed struct {
		Sessions []map[string]any `json:"sessions"`
	}
	if json.Unmarshal(result, &parsed) != nil {
		h.deliver(c, resultFrame(id, result))
		return
	}
	if parsed.Sessions == nil {
		parsed.Sessions = []map[string]any{}
	}
	h.mu.Lock()
	seen := map[string]bool{}
	for _, sm := range parsed.Sessions {
		sid, _ := sm["sessionId"].(string)
		if s := h.sessions[sid]; s != nil {
			seen[sid] = true
			sm["running"] = s.running > 0
			sm["pendingPermission"] = len(s.pending) > 0
		}
	}
	// Hosted sessions devin somehow doesn't list (e.g. brand-new). Skipped
	// under a content search — an unlisted entry never matched the query,
	// so appending it would be a false positive in the result list.
	if search == "" {
		for sid, s := range h.sessions {
			if !seen[sid] {
				parsed.Sessions = append(parsed.Sessions, map[string]any{
					"sessionId":         sid,
					"running":           s.running > 0,
					"pendingPermission": len(s.pending) > 0,
				})
			}
		}
	}
	h.mu.Unlock()
	out, _ := json.Marshal(map[string]any{"sessions": parsed.Sessions})
	h.deliver(c, resultFrameRaw(id, out))
}

// attach subscribes the client and replays journal events past afterSeq,
// then re-sends still-pending approvals the replay didn't already cover.
// needLoad tells the client to fall back to session/load.
func (h *Hub) attach(c *Client, id json.RawMessage, sid string, afterSeq uint64, cwd string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	s := h.sessions[sid]
	if s == nil {
		h.deliverLocked(c, resultFrameRaw(id, mustJSON(map[string]any{
			"sessionId": sid, "needLoad": true,
		})))
		return
	}
	// During an optimistic reset load the live journal is the loader's
	// private transaction state. Attach clients instead see the committed
	// pre-load snapshot: cursor validation, backlog and lastSeq all use that
	// visible state. A cursor inside the optimistic high-water range is
	// unserviceable from the snapshot (afterSeq >= visibleNextSeq below) and
	// correctly falls back to needLoad rather than consuming entries rollback
	// may invalidate.
	visibleJournal := s.journal
	visibleNextSeq := s.nextSeq
	visibleEpochStart := s.epochStart
	if snap := s.loadSnapshot; snap != nil {
		visibleJournal = snap.journal
		visibleNextSeq = snap.nextSeq
		visibleEpochStart = snap.epochStart
	}

	// The client's cursor is unservable two ways: the journal no longer
	// reaches back that far, or the cursor sits PAST the visible high-water
	// mark. afterSeq >= visibleNextSeq is unreachable within one visible epoch
	// — every servable seq the client saw was journaled here — so it can only
	// reference a dead/optimistic journal. Replaying nothing would diverge
	// silently AND pin the client's live floor above the visible epoch's seqs.
	// The reach-back floor is max(afterSeq+1, epochStart): a cursor from
	// before the current epoch (T2.4 load reset) only needs the journal
	// intact back to the epoch's first entry — the fresh epoch supersedes
	// the client's whole pre-reset history, so serving it replays exactly
	// the new canonical transcript (afterSeq=0 included). Within the
	// epoch the floor degenerates to the cursor itself, the plain
	// truncation check.
	floor := afterSeq + 1
	if visibleEpochStart > floor {
		floor = visibleEpochStart
	}
	visibleEarliest := visibleNextSeq
	if len(visibleJournal) > 0 {
		visibleEarliest = visibleJournal[0].seq
	}
	// A needLoad cursor predating the current epoch's start means the fresh
	// epoch itself no longer fits the ring: the reset replacement the client
	// needs is unservable too, so the needLoad carries the same reset signal
	// a servable replacement would. epochStart 1 is the first epoch — plain
	// truncation there is ordinary session/load territory, not a reset.
	epochResetUnservable := visibleEpochStart > 1 && afterSeq < visibleEpochStart
	if visibleEarliest > floor || afterSeq >= visibleNextSeq {
		res := map[string]any{
			"sessionId": sid, "needLoad": true, "lastSeq": visibleNextSeq - 1,
			"running": s.running > 0,
		}
		if epochResetUnservable {
			res["reset"] = true
		}
		if s.running > 0 {
			res["turnStartedAt"] = s.turnStartedAt
		}
		h.deliverLocked(c, resultFrameRaw(id, mustJSON(res)))
		return
	}
	// A session the hub never hosted — its entry was lazily created by
	// foreign traffic like a takeover's session/close — has no lastInfo
	// and no authority to serve history. Answering needLoad:false would
	// replay an empty journal and the client would never send
	// session/load, surfacing as a frozen empty transcript. A client
	// whose own session/load is still in flight is exempt: the response
	// subscribes it anyway.
	if len(s.lastInfo) == 0 && s.loaders[c] == 0 {
		res := map[string]any{
			"sessionId": sid, "needLoad": true, "lastSeq": visibleNextSeq - 1,
			"running": s.running > 0,
		}
		if epochResetUnservable {
			res["reset"] = true
		}
		if s.running > 0 {
			res["turnStartedAt"] = s.turnStartedAt
		}
		h.deliverLocked(c, resultFrameRaw(id, mustJSON(res)))
		return
	}
	h.subscribeLocked(c, s)
	// A session the hub re-created lazily (journal eviction, proc restart)
	// lost its recorded workspace — the client's hint re-homes /fs/write.
	// A recorded cwd stays authoritative; the hint only fills a gap.
	// It's trusted client input — a token holder can already pick any
	// cwd via session/new, so honoring it here widens nothing.
	if s.cwd == "" && cwd != "" {
		s.cwd = cwd
	}
	pendingVisible := 0
	for _, ar := range s.pending {
		if s.loadSnapshot != nil && ar.seq >= s.loadSnapshot.nextSeq {
			continue // hidden optimistic replay request
		}
		pendingVisible++
	}
	res := map[string]any{
		"sessionId":         sid,
		"needLoad":          false,
		"running":           s.running > 0,
		"lastSeq":           visibleNextSeq - 1,
		"pendingPermission": pendingVisible > 0,
	}
	if visibleEpochStart > 1 && afterSeq < visibleEpochStart {
		// Optional replacement signal (T2.4): the backlog below starts at the
		// visible epoch boundary even though the cursor predates it, so the
		// client must replace its transcript rather than append incrementally.
		// epochStart 1 is the first epoch: afterSeq=0 is an ordinary full
		// attach there, not a reset replacement.
		res["reset"] = true
	}
	if s.running > 0 {
		// Optional on the wire (C1): old bridges simply omit it, and old
		// clients ignore it — both directions keep working.
		res["turnStartedAt"] = s.turnStartedAt
	}
	if len(s.lastInfo) > 0 {
		res["session"] = s.lastInfo
	}
	h.deliverLocked(c, resultFrameRaw(id, mustJSON(res)))
	// Replay under the same lock so live events queue behind the backlog.
	for _, e := range visibleJournal {
		if e.seq <= afterSeq {
			continue
		}
		h.deliverLocked(c, h.replayWireLocked(s, e))
	}
	// Still-open approvals the replay just covered are in the backlog
	// already; the rest (older than afterSeq, evicted from the ring, or in a
	// rollback hole) are re-sent from the request's own frame copy. They go
	// WITHOUT a _seq: these are re-deliveries keyed by request id, not new
	// journal events — a stale/low _seq would trip seq-dedup on the client
	// and silently swallow a live permission.
	for _, ar := range s.pending {
		if s.loadSnapshot != nil && ar.seq >= s.loadSnapshot.nextSeq {
			// Part of the hidden optimistic replay, not of the visible
			// snapshot this client is attaching to.
			continue
		}
		if ar.seq <= afterSeq || !journalHasEntry(visibleJournal, ar.seq) {
			h.deliverLocked(c, ar.frame)
		}
	}
}

func (h *Hub) detach(c *Client, id json.RawMessage, sid string) {
	h.mu.Lock()
	if s := h.sessions[sid]; s != nil {
		h.unsubscribeLocked(c, s)
	}
	h.mu.Unlock()
	h.deliver(c, resultFrameRaw(id, json.RawMessage(`{}`)))
}

// replayWireLocked renders a journal entry for a re-attaching client:
// request/notification frames verbatim with _seq, client-request results
// wrapped as _devingo/event (their ids belong to other connections). Both
// wires were rendered once at journal time — replaying a full ring no
// longer re-marshals every entry under h.mu.
func (h *Hub) replayWireLocked(s *Session, e journalEntry) []byte {
	if e.kind == jResp {
		return e.wrapped
	}
	return e.seqed
}

// ------------------------------------------------------------ sessions ---

// getSessionLocked finds or lazily creates the session for an id on the
// proc identified by procKey — the caller's frame came from or is bound
// for that process, so a freshly recorded session rides it. Lazily
// covers journal-worthy traffic for sessions the hub never saw created
// (foreign sids in devin's stream).
func (h *Hub) getSessionLocked(sid, procKey string) *Session {
	if s := h.sessions[sid]; s != nil {
		return s
	}
	if len(h.sessions) >= maxHostedSessions {
		h.evictOldestIdleLocked()
	}
	s := &Session{
		id:         sid,
		procKey:    procKey,
		subs:       map[*Client]bool{},
		loaders:    map[*Client]int{},
		pending:    map[int64]*agentReq{},
		nextSeq:    1,
		epoch:      1,
		epochStart: 1,
		idleSince:  time.Now(),
	}
	h.sessions[sid] = s
	return s
}

func (s *Session) earliestSeq() uint64 {
	if len(s.journal) == 0 {
		return s.nextSeq // nothing journaled yet
	}
	return s.journal[0].seq
}

// finishLoadResetLocked settles one serialized session/load transaction.
// Success commits the optimistic epoch by dropping the snapshot; failure
// restores the pre-load epoch and canonical journal while preserving facts
// that genuinely happened inside the load window. It reports whether a reset
// epoch was committed.
//
// nextSeq is deliberately NOT part of the rollback: optimistic replay frames
// may already have been delivered to the loader, so their sequence numbers are
// burned. The restored journal can therefore contain holes; those holes are
// the tombstones of discarded replay entries and are never reused.
func (s *Session) finishLoadResetLocked(success bool) bool {
	snap := s.loadSnapshot
	if snap == nil {
		return false
	}
	if success {
		s.loadSnapshot = nil
		return true
	}

	// Everything in the optimistic journal sits at seq >= snap.nextSeq. Keep
	// only entries whose meaning is independent of the discarded replay:
	//   - jResp: real responses to client requests (the requester may already
	//     have consumed them, seq and all);
	//   - _devingo/* jNotif: gateway facts such as permission_resolved.
	// Ordinary session/update frames remain replay body, and jReq entries stay
	// out so a still-open runtime request is re-delivered by attach instead of
	// duplicated from a rolled-back replay.
	kept := make([]journalEntry, 0, len(s.journal))
	highWater := snap.nextSeq
	for _, e := range s.journal {
		if e.seq >= highWater {
			highWater = e.seq + 1
		}
		if e.seq < snap.nextSeq {
			continue
		}
		keep := e.kind == jResp
		if e.kind == jNotif {
			var head struct {
				Method string `json:"method"`
			}
			if json.Unmarshal(e.frame, &head) == nil {
				keep = strings.HasPrefix(head.Method, "_devingo/")
			}
		}
		if keep {
			kept = append(kept, e)
		}
	}
	if s.nextSeq < highWater {
		s.nextSeq = highWater
	}

	merged := make([]journalEntry, 0, len(snap.journal)+len(kept))
	merged = append(merged, snap.journal...)
	merged = append(merged, kept...)
	s.journal = merged
	s.jBytes = snap.jBytes
	for _, e := range kept {
		s.jBytes += len(e.frame)
	}
	// Snapshot+kept are capped separately while the transaction is open;
	// their merge must not silently exceed the logical ring bound.
	s.enforceJournalCapLocked()
	s.epoch = snap.epoch
	s.epochStart = snap.epochStart
	s.loadSnapshot = nil
	return false
}

func journalHasEntry(journal []journalEntry, seq uint64) bool {
	i := sort.Search(len(journal), func(i int) bool { return journal[i].seq >= seq })
	return i < len(journal) && journal[i].seq == seq
}

func (s *Session) hasEntry(seq uint64) bool {
	return journalHasEntry(s.journal, seq)
}

// enforceJournalCapLocked evicts the oldest entries past the ring caps —
// but never the newest/only entry: a single frame bigger than journalMaxBytes
// must not wipe the journal. Pending approvals keep their own copy in
// agentReq.frame, so eviction never strands an unanswered request.
func (s *Session) enforceJournalCapLocked() {
	for len(s.journal) > 1 &&
		(len(s.journal) > journalMaxEntries || s.jBytes > journalMaxBytes) {
		s.jBytes -= len(s.journal[0].frame)
		// Zero the slot before reslicing: the backing array stays
		// allocated, so an un-cleared entry would keep its frame
		// reachable (doubling the intended byte bound).
		s.journal[0] = journalEntry{}
		s.journal = s.journal[1:]
	}
}

// appendLocked journals one frame and reapplies the ring cap.
func (h *Hub) appendLocked(s *Session, kind byte, frame json.RawMessage, method string) journalEntry {
	e := journalEntry{seq: s.nextSeq, kind: kind, method: method,
		frame: append(json.RawMessage(nil), frame...)}
	e.seqed = withSeq(e)
	if kind == jResp {
		e.wrapped = wrapEventFrame(s.id, e)
	}
	s.nextSeq++
	s.journal = append(s.journal, e)
	s.jBytes += len(e.frame)
	s.enforceJournalCapLocked()
	return e
}

// broadcastJournalLocked stores a gateway-synthesized notification and
// pushes it live to subscribers (skipping `except`, e.g. the responder that
// just resolved the approval). Used for permission_resolved / agent_dead.
func (h *Hub) broadcastJournalLocked(s *Session, frame json.RawMessage, except *Client) {
	entry := h.appendLocked(s, jNotif, frame, "")
	for c := range s.audienceLocked() {
		if c != except {
			h.deliverLocked(c, entry.seqed)
		}
	}
}

func (h *Hub) subscribeLocked(c *Client, s *Session) {
	if c == nil || c.dead {
		return
	}
	s.subs[c] = true
	c.sessions[s] = true
	s.cancelIdleLocked()
}

func (h *Hub) unsubscribeLocked(c *Client, s *Session) {
	delete(s.subs, c)
	delete(s.loaders, c)
	delete(c.sessions, s)
	if s.lastPrompter == c {
		s.lastPrompter = nil
	}
	s.maybeArmIdleLocked(h)
}

// dropSessionLocked removes the session from the hub. With sendClose the
// agent-side lock is released via session/close (fire-and-forget).
func (h *Hub) dropSessionLocked(s *Session, sendClose bool) {
	delete(h.sessions, s.id)
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
	s.stopStallTimerLocked()
	for _, ar := range s.pending {
		delete(h.pendingAgent, ar.id)
		ar.timer.Stop()
	}
	for c := range s.subs {
		delete(c.sessions, s)
	}
	ptySessions.dropSession(s.id) // kill a terminal console bound to this session
	if sendClose {
		if p := h.procs[s.procKey]; p != nil && p.alive.Load() && p.isReady() {
			go h.callDevin(p, devinCallTimeout, "session/close",
				map[string]any{"sessionId": s.id})
		}
	}
	if s.procKey != "" {
		h.maybeReapProcLocked(s.procKey)
	}
}

// maybeReapProcLocked stops a non-default process once nothing needs it:
// no hosted session rides it and no request is still in flight on it. The
// resident default process is never reaped — it serves session/list and
// cold-start handshakes. The kill is async; procDied does the map removal.
func (h *Hub) maybeReapProcLocked(key string) {
	p := h.procs[key]
	if p == nil || key == "" {
		return
	}
	if p.draining {
		// markReady's drain pops the queue then dispatches outside the
		// lock — in that gap an op is neither queued nor pending yet, so
		// a reap here would eat a legitimately-parked request (M1).
		return
	}
	for _, s := range h.sessions {
		if s.procKey == key {
			return
		}
	}
	for _, cr := range h.pendingClient {
		if cr.proc == p {
			return
		}
	}
	if len(p.queue) > 0 {
		return // ops still parked behind the handshake
	}
	log.Printf("spawn-profile proc %q idle; stopping (pid %d)", key, p.pid)
	// Stop the routing first: while the spawn is still in flight p.cmd is
	// nil and killProcessTree is a no-op — left alive, the entry would
	// keep attracting new requests and the eventual process would leak.
	// Marked dead here, a late start instead fails its first gateway
	// write and tears itself down via failInit.
	p.alive.Store(false)
	if h.procs[key] == p {
		delete(h.procs, key)
	}
	go killProcessTree(p.cmd)
}

// maybeArmIdleLocked schedules the idle grace timer once a session holds
// nothing worth keeping: no subscribers, no running turn, no pending
// approvals. Any of those reappearing cancels it.
func (s *Session) maybeArmIdleLocked(h *Hub) {
	s.maybeArmIdleTTL(h, *idleTTL)
}

func (s *Session) maybeArmIdleTTL(h *Hub, ttl time.Duration) {
	idle := len(s.subs) == 0 && s.inflight == 0 && len(s.pending) == 0 && len(s.loaders) == 0
	if !idle {
		s.cancelIdleLocked()
		return
	}
	if s.idleTimer != nil {
		// Already counting down — but a shorter grace (the orphan reap)
		// must still pull the eviction earlier; a longer one never
		// extends it. idleSince stays at the moment the session became
		// idle, so the deadline is measured from idle, not from now.
		fireAt := s.idleSince.Add(ttl)
		if fireAt.Before(s.idleFireAt) {
			s.idleFireAt = fireAt
			s.idleTTL = ttl
			s.idleTimer.Reset(time.Until(fireAt))
		}
		return
	}
	s.idleSince = time.Now()
	s.idleFireAt = s.idleSince.Add(ttl)
	s.idleTTL = ttl
	s.idleTimer = time.AfterFunc(ttl, func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		s.idleTimer = nil
		if len(s.subs) == 0 && s.inflight == 0 && len(s.pending) == 0 && len(s.loaders) == 0 {
			log.Printf("session %s idle past %s; evicting", s.id, s.idleTTL)
			h.dropSessionLocked(s, true)
		}
	})
}

func (s *Session) cancelIdleLocked() {
	if s.idleTimer != nil {
		s.idleTimer.Stop()
		s.idleTimer = nil
	}
}

// ------------------------------------------------ prompt-stall watchdog ---

// armStallLocked starts the session's stall watchdog when a prompt goes
// in flight. One timer per session: overlapping prompts share it — the
// quiet window it measures is session-wide, not per prompt.
func (s *Session) armStallLocked(h *Hub) {
	if *promptStall <= 0 || s.stallTimer != nil {
		return
	}
	s.stallTimer = time.AfterFunc(*promptStall, func() { h.stallCheck(s) })
}

func (s *Session) stopStallTimerLocked() {
	if s.stallTimer != nil {
		s.stallTimer.Stop()
		s.stallTimer = nil
	}
}

// stallCheck is the watchdog's first fire. Activity inside the window
// means devin is still talking — re-arm for the remainder of a full quiet
// period. A genuine stall nudges devin with session/cancel and gives it
// stallCancelGrace to answer before the failure is synthesized.
func (h *Hub) stallCheck(s *Session) {
	h.mu.Lock()
	s.stallTimer = nil
	if s.running == 0 {
		h.mu.Unlock()
		return
	}
	if elapsed := time.Since(s.lastDevinActivity); elapsed < *promptStall {
		wait := *promptStall - elapsed
		s.stallTimer = time.AfterFunc(wait, func() { h.stallCheck(s) })
		h.mu.Unlock()
		return
	}
	p := h.procs[s.procKey]
	sid := s.id
	s.stallTimer = time.AfterFunc(stallCancelGrace, func() { h.stallAbort(s) })
	h.mu.Unlock()

	log.Printf("session %s: no devin activity for %s with a prompt in flight; sending session/cancel", sid, *promptStall)
	if p == nil {
		return
	}
	wire, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0", "method": "session/cancel",
		"params": map[string]any{"sessionId": sid},
	})
	if err := p.writeLine(wire); err != nil {
		log.Printf("session %s: stall cancel write: %v", sid, err)
	}
}

// stallAbort ends the grace window: any prompt of this session still
// unanswered gets a synthesized gateway error routed through the normal
// response path (running counts down, turn_running(false) broadcasts, the
// result journals). devin's real response arriving later matches no
// pending id and is dropped with a log — the client is never answered
// twice.
func (h *Hub) stallAbort(s *Session) {
	h.mu.Lock()
	s.stallTimer = nil
	var victims []struct {
		id int64
		p  *devinProc
	}
	for id, cr := range h.pendingClient {
		if cr.session == s && cr.promptCounted {
			victims = append(victims, struct {
				id int64
				p  *devinProc
			}{id, cr.proc})
		}
	}
	h.mu.Unlock()
	for _, v := range victims {
		log.Printf("session %s: prompt id %d still unanswered %s after cancel; synthesizing error",
			s.id, v.id, stallCancelGrace)
		wire, _ := json.Marshal(map[string]any{
			"jsonrpc": "2.0", "id": v.id,
			"error": map[string]any{
				"code":    -32000,
				"message": "Devin 长时间无响应，已结束本轮",
			},
		})
		h.onDevinLine(v.p, wire)
	}
}

// evictOldestIdleLocked drops the stalest fully-idle session when the
// hosted-session cap is hit. All-busy just goes one over the cap.
func (h *Hub) evictOldestIdleLocked() {
	var oldest *Session
	for _, s := range h.sessions {
		if len(s.subs) > 0 || s.inflight > 0 || len(s.pending) > 0 || len(s.loaders) > 0 {
			continue
		}
		if oldest == nil || s.idleSince.Before(oldest.idleSince) {
			oldest = s
		}
	}
	if oldest != nil {
		log.Printf("session cap %d reached; evicting idle session %s", maxHostedSessions, oldest.id)
		h.dropSessionLocked(oldest, true)
	}
}

// resolveAgentReq finishes a pending agent->client request: forwards the
// wire (a response or error) to devin when given, then journals + tells the
// room it resolved.
func (h *Hub) resolveAgentReq(ar *agentReq, outcome string, toDevin []byte) {
	h.mu.Lock()
	if h.pendingAgent[ar.id] != ar {
		h.mu.Unlock()
		return // another path won
	}
	delete(h.pendingAgent, ar.id)
	if ar.session != nil {
		delete(ar.session.pending, ar.id)
	}
	ar.timer.Stop()
	h.mu.Unlock()
	if len(toDevin) > 0 {
		h.forwardResponseToDevin(ar, toDevin)
	}
	if ar.session == nil {
		// Unscoped requests aren't journaled, but the routed client still
		// holds the request open — tell it the resolution happened.
		if ar.target != nil {
			h.deliver(ar.target, resolvedFrame("", ar.id, outcome))
		}
		return
	}
	h.mu.Lock()
	h.broadcastJournalLocked(ar.session, resolvedFrame(ar.session.id, ar.id, outcome), nil)
	ar.session.maybeArmIdleLocked(h)
	h.mu.Unlock()
}

// ------------------------------------------------------------ delivery ---

// deliver enqueues a frame for one client. A full queue means the consumer
// can't keep up — it gets kicked and must re-attach (the journal has what
// it missed).
func (h *Hub) deliver(c *Client, wire []byte) {
	h.mu.Lock()
	h.deliverLocked(c, wire)
	h.mu.Unlock()
}

func (h *Hub) deliverLocked(c *Client, wire []byte) {
	if c == nil || c.dead {
		return
	}
	kick := ""
	if queued := c.sendBytes.Load() + int64(len(wire)); queued > clientSendByteCap {
		kick = fmt.Sprintf("queued bytes %dM exceed the %dM cap",
			queued>>20, clientSendByteCap>>20)
	} else {
		select {
		case c.send <- wire:
			c.sendBytes.Add(int64(len(wire)))
			return
		default:
			kick = fmt.Sprintf("send queue full (%d entries)", len(c.send))
		}
	}
	log.Printf("client %s %s; kicking (re-attach replays the journal)", c.idStr(), kick)
	// Mark dead under the lock so no other locked path can send after
	// the channel is closed, then let the conn die asynchronously.
	c.dead = true
	close(c.send)
	go c.kick(1013, "send queue overflow; re-attach to replay")
}

// removeClient detaches a dead connection: subscriptions come off their
// sessions (arming idle timers) while in-flight requests stay registered —
// their responses still mark turn state and journal correctly. reapTTL > 0
// overrides the idle grace (oversized-frame orphan reap).
func (h *Hub) removeClient(c *Client, reapTTL time.Duration) {
	h.mu.Lock()
	if !c.dead {
		c.dead = true
		close(c.send)
	}
	// A kicked client arrives with dead already true — the teardown below
	// still has to run: subscriptions, loaders and membership all detach.
	delete(h.clients, c)
	for s := range c.sessions {
		delete(s.subs, c)
		if s.lastPrompter == c {
			s.lastPrompter = nil
		}
		if reapTTL > 0 {
			s.maybeArmIdleTTL(h, reapTTL)
		} else {
			s.maybeArmIdleLocked(h)
		}
	}
	c.sessions = map[*Session]bool{}
	// Loader bookkeeping is not tied to subscription membership: a client can
	// die while its first-ever load is still streaming. Remove its refcount and
	// any queued loads here; the active request itself remains owned by the
	// pending entry so its response still settles the journal epoch once.
	for _, s := range h.sessions {
		delete(s.loaders, c)
		if len(s.loadQueue) > 0 {
			kept := s.loadQueue[:0]
			for _, q := range s.loadQueue {
				if q.client != c {
					kept = append(kept, q)
				}
			}
			for i := len(kept); i < len(s.loadQueue); i++ {
				s.loadQueue[i] = queuedSessionLoad{}
			}
			s.loadQueue = kept
		}
	}
	for _, cr := range h.pendingClient {
		if cr.client == c {
			cr.client = nil
		}
	}
	h.mu.Unlock()
}

func (h *Hub) addClient(c *Client) {
	h.mu.Lock()
	h.clientSeq++
	c.connSeq = h.clientSeq
	if c.id.Load() == nil {
		c.id.Store("c-" + strconv.FormatInt(h.clientSeq, 10))
	}
	h.clients[c] = true
	h.mu.Unlock()
}

// -------------------------------------------------------------- calls ----

// callDevin issues a gateway-internal request and waits for the response
// frame (or ctx timeout). The waiter rides the same pendingClient map as
// client traffic.
func (h *Hub) callDevin(p *devinProc, timeout time.Duration, method string, params any) (json.RawMessage, error) {
	h.mu.Lock()
	internal := h.nextID + 1
	h.nextID = internal
	cr := &clientReq{proc: p, waiter: make(chan callResult, 1), method: method}
	h.pendingClient[internal] = cr
	h.mu.Unlock()

	msg := map[string]any{"jsonrpc": "2.0", "id": internal, "method": method}
	if params != nil {
		msg["params"] = params
	}
	wire, _ := json.Marshal(msg)
	if err := p.writeLine(wire); err != nil {
		h.mu.Lock()
		delete(h.pendingClient, internal)
		h.mu.Unlock()
		return nil, err
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case r := <-cr.waiter:
		if r.err != nil {
			return nil, r.err
		}
		var head rpcHead
		_ = json.Unmarshal(r.frame, &head)
		if len(head.Error) > 0 && string(head.Error) != "null" {
			var e struct {
				Code    int    `json:"code"`
				Message string `json:"message"`
			}
			_ = json.Unmarshal(head.Error, &e)
			return nil, fmt.Errorf("%s (code %d)", e.Message, e.Code)
		}
		if method == "initialize" {
			p.initResult = append(json.RawMessage(nil), head.Result...)
		}
		return head.Result, nil
	case <-timer.C:
		h.mu.Lock()
		delete(h.pendingClient, internal)
		h.mu.Unlock()
		return nil, fmt.Errorf("%s: no response within %s", method, timeout)
	}
}

// callSessionList backs _devingo/sessions — always over the resident process.
// A failed first handshake buys exactly one respawn; when that proc comes
// up healthy the list must run on it — falling off the loop would report
// "unavailable" while a perfectly good process sits idle. A non-empty
// search maps to session/list's content_search + with_message_excerpts
// (M9.1 — snake_case wire fields, devin-strings.txt).
func (h *Hub) callSessionList(cwd, search string) (json.RawMessage, error) {
	for attempts := 0; attempts < 2; attempts++ {
		p := h.ensureProc()
		if !p.readyClosed() {
			// Wait for the handshake instead of erroring: a session list
			// is exactly the cold-start demand.
			t := time.NewTimer(initReadyTimeout)
			select {
			case <-p.ready:
				t.Stop()
			case <-t.C:
				return nil, errors.New("devin process did not become ready")
			}
		}
		h.mu.Lock()
		initErr := p.initErr
		h.mu.Unlock()
		if initErr != nil {
			if attempts == 0 {
				continue // spawn failed once; respawn and retry
			}
			return nil, initErr
		}
		// devin rejects `params:null` for session/list — it wants the
		// (possibly empty) ListSessionsRequest object, always.
		params := map[string]any{}
		if cwd != "" {
			params["cwd"] = cwd
		}
		if search != "" {
			params["content_search"] = search
			params["with_message_excerpts"] = true
		}
		return h.callDevin(p, devinCallTimeout, "session/list", params)
	}
	return nil, errors.New("devin process unavailable")
}

// ------------------------------------------------------------- frames ----

// withSeq splices the top-level "_seq" field into a journaled frame. The
// frame is a JSON object by construction.
func withSeq(e journalEntry) []byte {
	f := e.frame
	if len(f) == 0 || f[0] != '{' {
		return f
	}
	out := make([]byte, 0, len(f)+24)
	out = append(out, '{')
	out = append(out, []byte(`"_seq":`+strconv.FormatUint(e.seq, 10)+`,`)...)
	return append(out, f[1:]...)
}

// wrapEventFrame renders a journaled client-request result for
// non-requester audiences as a _devingo/event notification.
func wrapEventFrame(sid string, e journalEntry) []byte {
	params, err := json.Marshal(map[string]any{
		"sessionId": sid,
		"event":     e.frame,
		// The answered request's method — lets subscribers confine turn-end
		// handling to session/prompt results instead of guessing from the
		// payload shape. Absent on frames journaled before this field.
		"reqMethod": e.method,
	})
	if err != nil {
		return nil
	}
	frame, err := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"method":  "_devingo/event",
		"params":  json.RawMessage(params),
	})
	if err != nil {
		return nil
	}
	return withSeq(journalEntry{seq: e.seq, frame: frame})
}

// resolvedFrame builds the _devingo/permission_resolved notification.
// sessionId is omitted for unscoped requests (they have none).
func resolvedFrame(sid string, reqID int64, outcome string) json.RawMessage {
	params := map[string]any{
		"requestId": reqID,
		"outcome":   outcome,
	}
	if sid != "" {
		params["sessionId"] = sid
	}
	b, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"method":  "_devingo/permission_resolved",
		"params":  params,
	})
	return b
}

// markerFrame builds a generic gateway notification (journaled + broadcast).
func markerFrame(method string, params map[string]any) json.RawMessage {
	b, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"method":  method,
		"params":  params,
	})
	return b
}

// userShellPrompt reports whether a session/prompt carries devin's
// user-shell marker (`!` commands execute in the shell, not as a turn).
func userShellPrompt(head rpcHead) bool {
	for _, b := range head.Params.Prompt {
		if b.Meta.UserShellCommand {
			return true
		}
	}
	return false
}

// broadcastTurnStateLocked pushes the authoritative in-flight-prompt state to
// subscribers on each 0↔nonzero transition of s.running. Clients render turn
// state from this signal instead of inferring it from update frames — a
// post-end straggler can no longer masquerade as a live turn.
//
// running=true frames carry startedAt (Unix ms, optional on the wire): the
// moment s.running last went 0 -> 1. It does not move when more prompts
// accrue mid-turn, so a reconnecting client times the turn from its real
// start rather than from the attach (C1 / T6.2). Old clients ignore it.
//
// Live-only, NOT journaled: attach/load already reports the same state
// atomically in its result, and a journaled copy would consume a _seq that
// old clients never ack — every turn edge would read as a withheld-frame gap
// and force a re-attach. Unsequenced also keeps it "live" on the client even
// inside a session/load replay window.
// Caller holds h.mu.
func (h *Hub) broadcastTurnStateLocked(s *Session) {
	params := map[string]any{
		"sessionId": s.id,
		"running":   s.running > 0,
	}
	if s.running > 0 {
		params["startedAt"] = s.turnStartedAt
	}
	wire := markerFrame("_devingo/turn_running", params)
	for c := range s.subs {
		h.deliverLocked(c, wire)
	}
	// Loaders too: during a load window they own the delivery pool, and a
	// turn edge inside it must not be missed.
	for c := range s.loaders {
		if !s.subs[c] {
			h.deliverLocked(c, wire)
		}
	}
}

func resultFrame(id json.RawMessage, result json.RawMessage) []byte {
	if len(result) == 0 {
		result = json.RawMessage(`{}`)
	}
	b, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0", "id": json.RawMessage(id), "result": result,
	})
	return b
}

func resultFrameRaw(id json.RawMessage, result []byte) []byte {
	return resultFrame(id, json.RawMessage(result))
}

func errorFrame(id json.RawMessage, code int, msg string) []byte {
	b, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0",
		"id":      json.RawMessage(id),
		"error":   map[string]any{"code": code, "message": msg},
	})
	return b
}

func rewriteID(frame []byte, newID json.RawMessage) []byte {
	var m map[string]json.RawMessage
	if json.Unmarshal(frame, &m) != nil {
		return frame
	}
	m["id"] = newID
	// json.Marshal HTML-escapes <>& inside strings — harmless for a
	// parser but it rewrites prompt text byte-wise, and every journaled
	// copy diverges from what the client actually sent. The encoder
	// variant keeps the bytes literal.
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(m); err != nil {
		return frame
	}
	return bytes.TrimRight(buf.Bytes(), "\n")
}

func rawInt(n int64) json.RawMessage {
	return json.RawMessage(strconv.FormatInt(n, 10))
}

// parseInternalID decodes the numeric ids the gateway issues. Agent-side
// ids (strings, other numbers) are rejected — only our counter is routable.
func parseInternalID(id json.RawMessage) (int64, bool) {
	s := strings.TrimSpace(string(id))
	if s == "" || s == "null" {
		return 0, false
	}
	n, err := strconv.ParseInt(s, 10, 64)
	return n, err == nil
}

func mustJSON(v any) []byte {
	b, _ := json.Marshal(v)
	return b
}

func truncStr(s string, n int) string {
	if len(s) > n {
		return s[:n] + "…"
	}
	return s
}

// ---------------------------------------------------------------- fs -----

// Sentinel errors for /fs/write — the handler maps them to status codes.
// errWriteFailed sanitizes filesystem errors: raw err strings carry
// absolute server paths and must not reach the client.
var (
	errSessionNotHosted = errors.New("session has no hosted workspace")
	errPathOutside      = errors.New("path escapes the session workspace")
	errWriteFailed      = errors.New("write failed")
)

// sessionCwd resolves the session's recorded workspace root — the lookup
// shared by /fs/write and /git/diff.
func (h *Hub) sessionCwd(sid string) (string, error) {
	h.mu.Lock()
	var cwd string
	if s := h.sessions[sid]; s != nil {
		cwd = s.cwd
	}
	h.mu.Unlock()
	if cwd == "" {
		return "", errSessionNotHosted
	}
	return cwd, nil
}

// writeSessionFile writes content at path inside the session's recorded
// workspace. path must be relative and contained: a literal-clean check
// kills "."-padded traversals, and the deepest existing ancestor is then
// symlink-resolved so a mid-path symlink can't smuggle the target outside.
// Both sides go through filepath.Rel — a prefix-shared sibling (/work2 vs
// /work) never passes.
func (h *Hub) writeSessionFile(sid, path, content string) error {
	cwd, err := h.sessionCwd(sid)
	if err != nil {
		return err
	}
	root, err := filepath.Abs(cwd)
	if err != nil {
		return errSessionNotHosted
	}
	root, err = filepath.EvalSymlinks(root)
	if err != nil {
		return errSessionNotHosted // workspace no longer exists
	}
	clean := filepath.Clean(path)
	if filepath.IsAbs(clean) || filepath.VolumeName(clean) != "" ||
		clean == ".." || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return errPathOutside
	}
	target := filepath.Join(root, clean)
	if rel, err := filepath.Rel(root, target); err != nil ||
		rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return errPathOutside
	}
	// Resolve the deepest existing ancestor: a symlink anywhere along the
	// remaining path would already have made the literal Rel check lie, and
	// MkdirAll itself must not create directories outside the workspace.
	ancestor := filepath.Dir(target)
	for {
		if _, err := os.Lstat(ancestor); err == nil {
			break
		}
		parent := filepath.Dir(ancestor)
		if parent == ancestor { // reached the volume root without an existing parent
			return errPathOutside
		}
		ancestor = parent
	}
	resolved, err := filepath.EvalSymlinks(ancestor)
	if err != nil {
		return errPathOutside
	}
	if rel, err := filepath.Rel(root, resolved); err != nil ||
		rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return errPathOutside
	}
	if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
		return errWriteFailed
	}
	// Write via a temp file inside root + rename: os.WriteFile would
	// follow a final-component symlink or share an inode through a
	// hardlink — both escape the containment checks above. Rename
	// replaces the directory entry outright; readers also get the file
	// atomically instead of a mid-write truncation.
	tmp, err := os.CreateTemp(root, ".devingo-write-*")
	if err != nil {
		return errWriteFailed
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.WriteString(content); err != nil {
		tmp.Close()
		return errWriteFailed
	}
	if err := tmp.Chmod(0o644); err != nil {
		tmp.Close()
		return errWriteFailed
	}
	if err := tmp.Close(); err != nil {
		return errWriteFailed
	}
	if err := os.Rename(tmp.Name(), target); err != nil {
		return errWriteFailed
	}
	return nil
}

// -------------------------------------------------------------- fs/list ---

// fsListMaxFiles caps the paths /fs/list returns — the composer's @file
// picker only needs enough entries for type-ahead.
const fsListMaxFiles = 2000

// sessionFsList returns the session workspace's file paths (cwd-relative):
// `git ls-files --cached --others --exclude-standard` — tracked files plus
// non-ignored untracked files, the same tree view the agent works against.
// `-- .` confines a workspace rooted inside a larger repo to its subtree
// (N6.2).
func (h *Hub) sessionFsList(sid string) ([]string, bool, error) {
	cwd, err := h.sessionCwd(sid)
	if err != nil {
		return nil, false, err
	}
	return fsListFlat(cwd)
}

// fsListFlat is sessionFsList's git half, shared by GET /fs/list's flat
// mode where the root resolved through sessionId-or-cwd instead (W8.1).
func fsListFlat(cwd string) ([]string, bool, error) {
	ctx, cancel := context.WithTimeout(context.Background(), gitDiffTimeout)
	defer cancel()
	names, err := gitLines(ctx, "-C", cwd, "ls-files", "-z",
		"--cached", "--others", "--exclude-standard", "--", ".")
	if err != nil {
		return nil, false, err
	}
	truncated := false
	if len(names) > fsListMaxFiles {
		names = names[:fsListMaxFiles]
		truncated = true
	}
	// A nil slice encodes as `files: null` — the client expects an array.
	if names == nil {
		names = []string{}
	}
	return names, truncated, nil
}

// ------------------------------------------------------------ fs/search ---

// fsSearchMaxEntries caps the filesystem walk behind /fs/search — a huge
// workspace must not pin the request goroutine on an unbounded scan.
const fsSearchMaxEntries = 50000

// fsSearchSkipDirs holds directory basenames the search never descends
// into: VCS/IDE metadata and dependency/build trees that bury a
// workspace's own files (A7.3).
var fsSearchSkipDirs = map[string]bool{
	".git": true, ".hg": true, ".svn": true,
	".idea": true, ".vscode": true, ".gradle": true,
	".next": true, ".cache": true,
	"node_modules": true, "build": true, "dist": true, "out": true,
	"target": true, "vendor": true, "coverage": true, "__pycache__": true,
}

// fsSearchItem is one /fs/search result. Score is unexported — it only
// orders the list server-side.
type fsSearchItem struct {
	RelPath string `json:"relPath"`
	Kind    string `json:"kind"` // "file" | "directory"
	score   int
}

// sessionFsSearch fuzzy-matches files AND directories under the session's
// recorded workspace (the @-picker backs /fs/list's tracked-files-only
// view with this full walk). WalkDir never follows symlinks, so a linked
// dir can't escape the root; the filepath.Rel check is belt and braces
// for the returned relPaths. Ranking: exact > basename prefix > path
// prefix > basename/path contains > subsequence, then shorter wins.
func (h *Hub) sessionFsSearch(sid, query string, limit int) ([]fsSearchItem, bool, error) {
	cwd, err := h.sessionCwd(sid)
	if err != nil {
		return nil, false, err
	}
	root, err := filepath.Abs(cwd)
	if err != nil {
		return nil, false, errSessionNotHosted
	}
	root, err = filepath.EvalSymlinks(root)
	if err != nil {
		return nil, false, errSessionNotHosted // workspace no longer exists
	}
	q := strings.ToLower(strings.TrimSpace(query))
	var items []fsSearchItem
	visited := 0
	truncated := false
	// A stalled filesystem mustn't park the request goroutine — same
	// discipline as gitDiffTimeout, checked sparsely.
	deadline := time.Now().Add(5 * time.Second)
	_ = filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			if path == root {
				return fs.SkipAll // unreadable root — nothing to report
			}
			if d != nil && d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if path == root {
			return nil
		}
		if d.IsDir() && fsSearchSkipDirs[d.Name()] {
			return filepath.SkipDir
		}
		visited++
		if visited > fsSearchMaxEntries ||
			(visited&0x3FF == 0 && time.Now().After(deadline)) {
			truncated = true
			return fs.SkipAll
		}
		rel, rerr := filepath.Rel(root, path)
		if rerr != nil || rel == ".." ||
			strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
			if d.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		rel = filepath.ToSlash(rel)
		kind := "file"
		if d.IsDir() {
			kind = "directory"
		}
		score := fsSearchScore(rel, q)
		if score >= 0 {
			items = append(items, fsSearchItem{RelPath: rel, Kind: kind, score: score})
		}
		return nil
	})
	sort.SliceStable(items, func(i, j int) bool {
		a, b := items[i], items[j]
		if a.score != b.score {
			return a.score < b.score
		}
		if len(a.RelPath) != len(b.RelPath) {
			return len(a.RelPath) < len(b.RelPath)
		}
		return a.RelPath < b.RelPath
	})
	if limit > 0 && len(items) > limit {
		items = items[:limit]
		truncated = true
	}
	if items == nil {
		items = []fsSearchItem{}
	}
	return items, truncated, nil
}

// fsSearchScore ranks rel against the lowercase query: -1 means no match,
// lower is better. Basename hits outrank deeper path hits; a subsequence
// ("fuzzy") match trails all literal ones.
func fsSearchScore(rel, q string) int {
	if q == "" {
		return 0
	}
	low := strings.ToLower(rel)
	base := low
	if i := strings.LastIndexByte(low, '/'); i >= 0 {
		base = low[i+1:]
	}
	switch {
	case base == q:
		return 0
	case low == q:
		return 1
	case strings.HasPrefix(base, q):
		return 2
	case strings.HasPrefix(low, q):
		return 3
	case strings.Contains(base, q):
		return 4
	case strings.Contains(low, q):
		return 5
	case isSubsequence(q, base):
		return 6
	case isSubsequence(q, low):
		return 7
	}
	return -1
}

// isSubsequence reports whether needle's bytes appear in haystack in
// order — the cheap fuzzy-match behind /fs/search.
func isSubsequence(needle, haystack string) bool {
	if needle == "" {
		return true
	}
	i := 0
	for j := 0; j < len(haystack) && i < len(needle); j++ {
		if haystack[j] == needle[i] {
			i++
		}
	}
	return i == len(needle)
}

// ------------------------------------------------------------- fs/tree ---

// Sentinel errors for /fs/list's dir mode and /fs/read (W8.1) — the
// handlers map them like errSessionNotHosted/errPathOutside above.
var (
	errFsNotFound = errors.New("path not found")
	errFsNotDir   = errors.New("not a directory")
	errFsNotFile  = errors.New("not a regular file")
)

// fsDirEntry is one /fs/list dir-mode row: a single level of the workspace
// tree. Ignored is one batched `git check-ignore` verdict per listing.
type fsDirEntry struct {
	Name    string `json:"name"`
	RelPath string `json:"relPath"`
	Kind    string `json:"kind"` // "file" | "directory"
	Size    int64  `json:"size"`
	Ignored bool   `json:"ignored"`
}

// fsDirMaxEntries caps one listing — a pathological directory must not pin
// the request goroutine or bury the client.
const fsDirMaxEntries = 2000

// fsBrowseRoot resolves the workspace root a /fs request operates inside:
// a hosted sessionId's recorded cwd wins; otherwise a client-supplied
// ?cwd= is honoured only inside a hosted session's workspace — a raw path
// must never let a bearer holder roam the server's filesystem (W8.1).
func (h *Hub) fsBrowseRoot(sid, cwdParam string) (string, error) {
	if sid != "" {
		if root, err := h.sessionCwd(sid); err == nil {
			return root, nil
		}
		// An unknown sid falls through: the explicit cwd still names a
		// workspace when some hosted session records the same tree.
	}
	if cwdParam == "" {
		return "", errSessionNotHosted
	}
	resolved, err := filepath.Abs(cwdParam)
	if err != nil {
		return "", errPathOutside
	}
	if resolved, err = filepath.EvalSymlinks(resolved); err != nil {
		return "", errSessionNotHosted // workspace no longer exists
	}
	h.mu.Lock()
	var roots []string
	for _, s := range h.sessions {
		if s.cwd != "" {
			roots = append(roots, s.cwd)
		}
	}
	h.mu.Unlock()
	for _, r := range roots {
		rr, err := filepath.Abs(r)
		if err != nil {
			continue
		}
		if rr, err = filepath.EvalSymlinks(rr); err != nil {
			continue
		}
		if rel, err := filepath.Rel(rr, resolved); err == nil &&
			rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
			return resolved, nil
		}
	}
	return "", errPathOutside
}

// fsResolveTarget maps a client relPath inside root to its canonical
// absolute path: the literal-clean check kills "."-padded traversals and
// EvalSymlinks resolves the full target, so a mid-path symlink can't
// smuggle reads outside the workspace — the same two-step containment
// /fs/write enforces.
func fsResolveTarget(root, relPath string) (string, error) {
	clean := filepath.Clean(relPath)
	if filepath.IsAbs(clean) || filepath.VolumeName(clean) != "" ||
		clean == ".." || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return "", errPathOutside
	}
	target := filepath.Join(root, clean)
	resolved, err := filepath.EvalSymlinks(target)
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return "", errFsNotFound
		}
		return "", errPathOutside
	}
	if rel, err := filepath.Rel(root, resolved); err != nil ||
		rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return "", errPathOutside
	}
	return resolved, nil
}

// sessionFsDir lists ONE directory level inside the resolved workspace —
// the 文件 sheet's lazy tree (W8.1). relPath "" / "." lists the root; the
// .git entry is dropped like t3code's browse. Folders sort first, then
// case-insensitive alpha, matching the client's tree order.
func (h *Hub) sessionFsDir(sid, cwdParam, relPath string) ([]fsDirEntry, bool, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return nil, false, err
	}
	if root, err = filepath.Abs(root); err != nil {
		return nil, false, errSessionNotHosted
	}
	if root, err = filepath.EvalSymlinks(root); err != nil {
		return nil, false, errSessionNotHosted
	}
	target, err := fsResolveTarget(root, relPath)
	if err != nil {
		return nil, false, err
	}
	fi, err := os.Stat(target)
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, false, errFsNotFound
		}
		return nil, false, errFsNotFound
	}
	if !fi.IsDir() {
		return nil, false, errFsNotDir
	}
	// The entry relPaths clients quote back at us stay request-relative.
	base := filepath.ToSlash(filepath.Clean(relPath))
	if base == "." {
		base = ""
	}
	dirents, err := os.ReadDir(target)
	if err != nil {
		return nil, false, errFsNotFound
	}
	entries := make([]fsDirEntry, 0, len(dirents))
	truncated := false
	for _, d := range dirents {
		name := d.Name()
		if name == ".git" {
			continue
		}
		kind := "file"
		var size int64
		switch {
		case d.IsDir():
			kind = "directory"
		case d.Type()&fs.ModeSymlink != 0:
			// A link surviving the containment check adopts its target's
			// kind; links escaping the root (or dangling) are hidden —
			// they'd 403 on expand/read anyway.
			resolved, rerr := filepath.EvalSymlinks(filepath.Join(target, name))
			if rerr != nil {
				continue
			}
			if rel, rerr := filepath.Rel(root, resolved); rerr != nil ||
				rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
				continue
			}
			st, serr := os.Stat(resolved)
			if serr != nil {
				continue
			}
			if st.IsDir() {
				kind = "directory"
			} else if st.Mode().IsRegular() {
				size = st.Size()
			} else {
				continue
			}
		case d.Type().IsRegular():
			if info, ierr := d.Info(); ierr == nil {
				size = info.Size()
			}
		default:
			continue // fifos, sockets, devices — nothing to list or read
		}
		rel := name
		if base != "" {
			rel = base + "/" + name
		}
		entries = append(entries, fsDirEntry{
			Name: name, RelPath: rel, Kind: kind, Size: size,
		})
	}
	sort.SliceStable(entries, func(i, j int) bool {
		a, b := entries[i], entries[j]
		if (a.Kind == "directory") != (b.Kind == "directory") {
			return a.Kind == "directory"
		}
		return strings.ToLower(a.Name) < strings.ToLower(b.Name)
	})
	if len(entries) > fsDirMaxEntries {
		entries = entries[:fsDirMaxEntries]
		truncated = true
	}
	markIgnored(root, entries)
	return entries, truncated, nil
}

// markIgnored sets Ignored via ONE `git check-ignore -z --stdin` batch —
// t3code's classification: exit 0 lists ignored inputs verbatim, exit 1
// means none, anything else (no git, no repo) leaves entries unflagged.
func markIgnored(root string, entries []fsDirEntry) {
	if len(entries) == 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitDiffTimeout)
	defer cancel()
	// Outside a work tree check-ignore only fattals — skip the spawn so a
	// plain-folder listing doesn't pay a doomed git exec per page (and
	// rev-parse handles .git files, worktrees and nested roots correctly).
	inside, err := exec.CommandContext(ctx, "git", "-C", root,
		"rev-parse", "--is-inside-work-tree").Output()
	if err != nil || strings.TrimSpace(string(inside)) != "true" {
		return
	}
	// Slash-separated input: git treats '/' as its separator on every OS,
	// and -z output echoes the input verbatim, so lookups match exactly.
	var in strings.Builder
	for _, e := range entries {
		in.WriteString(e.RelPath)
		in.WriteByte(0)
	}
	cmd := exec.CommandContext(ctx, "git", "-C", root,
		"check-ignore", "-z", "--stdin")
	cmd.Stdin = strings.NewReader(in.String())
	out, err := cmd.Output()
	if err != nil {
		return // exit 1 (none ignored) and real failures share the zero map
	}
	ignored := map[string]bool{}
	for _, p := range strings.Split(string(out), "\x00") {
		ignored[p] = true
	}
	for i := range entries {
		entries[i].Ignored = ignored[entries[i].RelPath]
	}
}

// fsReadMaxBytes caps /fs/read payloads — the viewer never pages (W8.1).
const fsReadMaxBytes = 1 << 20

// sessionFsRead returns up to fsReadMaxBytes of a workspace file —
// binary detection and mime stay the handler's call.
func (h *Hub) sessionFsRead(sid, cwdParam, relPath string) ([]byte, bool, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return nil, false, err
	}
	if root, err = filepath.Abs(root); err != nil {
		return nil, false, errSessionNotHosted
	}
	if root, err = filepath.EvalSymlinks(root); err != nil {
		return nil, false, errSessionNotHosted
	}
	target, err := fsResolveTarget(root, relPath)
	if err != nil {
		return nil, false, err
	}
	fi, err := os.Stat(target)
	if err != nil {
		return nil, false, errFsNotFound
	}
	if fi.IsDir() {
		return nil, false, errFsNotFile
	}
	if !fi.Mode().IsRegular() {
		return nil, false, errFsNotFile
	}
	f, err := os.Open(target)
	if err != nil {
		return nil, false, errFsNotFound
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, fsReadMaxBytes+1))
	if err != nil {
		return nil, false, errFsNotFound
	}
	truncated := len(data) > fsReadMaxBytes
	if truncated {
		data = data[:fsReadMaxBytes]
	}
	return data, truncated, nil
}

// ---------------------------------------------------------------- git -----

const (
	// gitDiffTimeout bounds one `git diff` — the request goroutine must
	// never park on a wedged repository.
	gitDiffTimeout = 15 * time.Second
	// gitDiffMaxOutput caps the patch returned to the app (~4 MiB).
	gitDiffMaxOutput = 4 << 20
	// Synthesized untracked-file sections stay bounded so a stray
	// unignored pile can't eat the whole patch budget.
	gitUntrackedMaxFiles = 100
	gitUntrackedMaxFile  = 256 << 10
)

// sessionGitDiff returns the session workspace's uncommitted changes.
// Tracked edits come from `git diff HEAD -- .` (`--cached` on an unborn
// HEAD, where the index is the only base); `--relative` + the `.` pathspec
// keep a workspace rooted inside a larger repo confined to its own subtree
// and print paths cwd-relative. `git diff` never reports untracked files —
// exactly the files an agent just wrote — so `git ls-files --others` names
// them and their contents are appended as synthesized all-add sections.
// Output past gitDiffMaxOutput is cut and flagged truncated; raw git
// stderr (absolute paths) stays server-side in the log.
func (h *Hub) sessionGitDiff(sid string) (string, bool, error) {
	cwd, err := h.sessionCwd(sid)
	if err != nil {
		return "", false, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitDiffTimeout)
	defer cancel()
	return workspaceGitDiff(ctx, cwd, "", ".")
}

// workspaceGitDiff is sessionGitDiff's engine shared with GET /git/diff
// (W8.2): [base] "" means the uncommitted default (HEAD, or --cached on
// an unborn HEAD), any other value diffs that ref against the worktree —
// the branch-review mode. [pathspec] confines the diff inside cwd
// ("." or a validated single file); untracked files under it still get
// synthesized all-add sections.
func workspaceGitDiff(ctx context.Context, cwd, base, pathspec string) (string, bool, error) {
	args := []string{"-C", cwd, "diff", "--no-color", "--relative"}
	switch {
	case base != "":
		args = append(args, base)
	case exec.CommandContext(ctx, "git", "-C", cwd,
		"rev-parse", "--verify", "-q", "HEAD").Run() == nil:
		args = append(args, "HEAD")
	default:
		// Unborn HEAD: no commit to diff against — the staged tree is it.
		args = append(args, "--cached")
	}
	args = append(args, "--", pathspec)

	var buf bytes.Buffer
	patch, truncated, err := gitStdout(ctx, gitDiffMaxOutput, args...)
	if err != nil {
		return "", false, err
	}
	buf.Write(patch)

	// `-z` keeps odd filenames unescaped; ls-files paths are cwd-relative.
	names, err := gitLines(ctx, "-C", cwd, "ls-files", "-z",
		"--others", "--exclude-standard", "--", pathspec)
	if err == nil {
		for i, rel := range names {
			if buf.Len() >= gitDiffMaxOutput || i >= gitUntrackedMaxFiles {
				truncated = true
				break
			}
			buf.WriteString(untrackedSection(cwd, rel))
		}
	}
	return buf.String(), truncated, nil
}

// gitStdout runs git with a hard cap on captured stdout. On cap overflow
// the process is killed rather than left parked on a full pipe. Raw stderr
// is logged but never returned — it can carry absolute server paths.
func gitStdout(ctx context.Context, cap int64, args ...string) ([]byte, bool, error) {
	cmd := exec.CommandContext(ctx, "git", args...)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, false, err
	}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		return nil, false, err
	}
	lr := &io.LimitedReader{R: stdout, N: cap + 1}
	out, _ := io.ReadAll(lr)
	if lr.N <= 0 {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		return out[:cap], true, nil
	}
	if err := cmd.Wait(); err != nil {
		if se := strings.TrimSpace(stderr.String()); se != "" {
			log.Printf("git %v failed: %s", args[:2], se)
			return nil, false, errors.New("git command failed")
		}
		return nil, false, err
	}
	return out, false, nil
}

// gitLines returns git's NUL-terminated (-z) stdout split into entries.
func gitLines(ctx context.Context, args ...string) ([]string, error) {
	out, _, err := gitStdout(ctx, 1<<20, args...)
	if err != nil {
		return nil, err
	}
	var lines []string
	for _, l := range strings.Split(string(out), "\x00") {
		if l != "" {
			lines = append(lines, l)
		}
	}
	return lines, nil
}

// untrackedSection renders one untracked file as a unified all-add section
// so it parses like a real diff entry. Binary or oversized files degrade
// to git's "Binary files … differ" marker; a symlink gets its 120000
// one-liner rather than being followed outside the workspace.
func untrackedSection(cwd, rel string) string {
	var b strings.Builder
	qa, qb := gitQuotePath("a/"+rel), gitQuotePath("b/"+rel)
	fmt.Fprintf(&b, "diff --git %s %s\n", qa, qb)
	p := filepath.Join(cwd, rel)
	if fi, err := os.Lstat(p); err == nil && fi.Mode()&os.ModeSymlink != 0 {
		if tgt, err := os.Readlink(p); err == nil {
			fmt.Fprintf(&b, "new file mode 120000\n--- /dev/null\n+++ %s\n"+
				"@@ -0,0 +1,1 @@\n+%s\n", qb, tgt)
			return b.String()
		}
	}
	b.WriteString("new file mode 100644\n")
	f, err := os.Open(p)
	if err != nil {
		fmt.Fprintf(&b, "Binary files /dev/null and %s differ\n", qb)
		return b.String()
	}
	data, err := io.ReadAll(io.LimitReader(f, int64(gitUntrackedMaxFile)+1))
	f.Close()
	if err != nil || len(data) > gitUntrackedMaxFile || isBinaryContent(data) {
		fmt.Fprintf(&b, "Binary files /dev/null and %s differ\n", qb)
		return b.String()
	}
	fmt.Fprintf(&b, "--- /dev/null\n+++ %s\n", qb)
	text := strings.ReplaceAll(string(data), "\r\n", "\n")
	lines := strings.Split(text, "\n")
	if lines[len(lines)-1] == "" {
		lines = lines[:len(lines)-1]
	}
	if len(lines) == 0 {
		return b.String() // empty file: headers only, same as real git
	}
	fmt.Fprintf(&b, "@@ -0,0 +1,%d @@\n", len(lines))
	for _, l := range lines {
		b.WriteByte('+')
		b.WriteString(l)
		b.WriteByte('\n')
	}
	if !strings.HasSuffix(text, "\n") {
		b.WriteString("\\ No newline at end of file\n")
	}
	return b.String()
}

// gitQuotePath quotes a header path the way git does — bare when safe,
// C-quoted "…" with escapes and \NNN octal bytes otherwise.
func gitQuotePath(p string) string {
	safe := !strings.ContainsAny(p, " \"\\")
	for i := 0; safe && i < len(p); i++ {
		if p[i] < 0x20 || p[i] > 0x7e {
			safe = false
		}
	}
	if safe {
		return p
	}
	var b strings.Builder
	b.WriteByte('"')
	for i := 0; i < len(p); i++ {
		switch c := p[i]; c {
		case '"':
			b.WriteString(`\"`)
		case '\\':
			b.WriteString(`\\`)
		case '\n':
			b.WriteString(`\n`)
		case '\t':
			b.WriteString(`\t`)
		case '\r':
			b.WriteString(`\r`)
		default:
			if c < 0x20 || c > 0x7e {
				fmt.Fprintf(&b, `\%03o`, c)
			} else {
				b.WriteByte(c)
			}
		}
	}
	b.WriteByte('"')
	return b.String()
}

// isBinaryContent is git's own heuristic: a NUL byte in the first 8 KiB.
func isBinaryContent(b []byte) bool {
	n := len(b)
	if n > 8192 {
		n = 8192
	}
	return bytes.IndexByte(b[:n], 0) >= 0
}

// ------------------------------------------------------------ git ops -----

// W8.2: status/branch/commit/push/pull over the same session-cwd
// confinement as /fs — every op resolves its root through fsBrowseRoot
// (hosted sessionId, or a ?cwd= proven inside a hosted workspace), runs
// one exec.CommandContext with args arrays (never a shell), and answers
// under gitOpTimeout.

const (
	// gitOpTimeout bounds a whole /git/* request — status fans out into
	// several cheap git reads that share the one deadline.
	gitOpTimeout = 30 * time.Second
	// gitOpMaxOutput caps the combined stdout+stderr a mutation echoes
	// back for the sheet's confirmation line.
	gitOpMaxOutput = 8 << 10
)

// Sentinel errors the /git/* handlers map to status codes.
var (
	errGitNotRepo = errors.New("not a git repository")
	errGitBadRef  = errors.New("invalid branch name")
	errGitBadPath = errors.New("invalid file path")
	errGitNoFiles = errors.New("files is required")
	errGitNoMsg   = errors.New("message is required")
	errGitNoBase  = errors.New("no merge base with the default branch")
	errGitTooMany = errors.New("too many files selected")
)

// gitOpEnv disables interactive waits: a push over https must fail fast
// instead of parking on a credential prompt or a pager the phone can't
// see. Empty ASKPASS vars are the CI-standard kill for interactive
// credential helpers (askpass/manager GUIs) — TERMINAL_PROMPT alone
// doesn't cover them.
var gitOpEnv = append(os.Environ(),
	"GIT_TERMINAL_PROMPT=0", "GIT_PAGER=cat", "PAGER=cat",
	"GIT_ASKPASS=", "SSH_ASKPASS=", "SSH_ASKPASS_REQUIRE=never")

// gitStatusFile is one /git/status row: the porcelain path folded to one
// letter plus its numstat counts (untracked files count their own lines).
type gitStatusFile struct {
	Path       string `json:"path"`
	Status     string `json:"status"` // A|M|D|R|C|U|?
	Insertions int    `json:"insertions"`
	Deletions  int    `json:"deletions"`
}

// gitStatusResult is the /git/status payload.
type gitStatusResult struct {
	IsRepo          bool            `json:"isRepo"`
	Branch          string          `json:"branch"`
	IsDefaultBranch bool            `json:"isDefaultBranch"`
	Ahead           int             `json:"ahead"`
	Behind          int             `json:"behind"`
	Files           []gitStatusFile `json:"files"`
}

// gitBranchesResult is the /git/branches payload.
type gitBranchesResult struct {
	Current       string   `json:"current"`
	DefaultBranch string   `json:"defaultBranch"`
	Branches      []string `json:"branches"`
}

// sessionGitStatus reports branch + dirty state inside the workspace. A
// workspace that isn't a repo answers {isRepo:false} 200 — it's a state,
// not a failure.
func (h *Hub) sessionGitStatus(sid, cwdParam string) (*gitStatusResult, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	res := &gitStatusResult{Files: []gitStatusFile{}}
	if requireGitRepo(ctx, root) != nil {
		return res, nil
	}
	res.IsRepo = true
	if out, _, err := gitStdout(ctx, 4<<10, "-C", root,
		"symbolic-ref", "--short", "-q", "HEAD"); err == nil {
		res.Branch = strings.TrimSpace(string(out))
	}
	if res.Branch == "" {
		// Detached HEAD: the short sha still names where the work sits.
		if out, _, err := gitStdout(ctx, 4<<10, "-C", root,
			"rev-parse", "--short", "HEAD"); err == nil {
			res.Branch = "detached:" + strings.TrimSpace(string(out))
		}
	}
	res.IsDefaultBranch = res.Branch != "" &&
		res.Branch == gitDefaultBranch(ctx, root)
	// @{upstream} fails when none is set — ahead/behind stay 0.
	if out, _, err := gitStdout(ctx, 4<<10, "-C", root, "rev-list",
		"--left-right", "--count", "HEAD...@{upstream}"); err == nil {
		fmt.Sscanf(string(out), "%d\t%d", &res.Ahead, &res.Behind)
	}
	files, err := gitStatusFiles(ctx, root)
	if err != nil {
		// A corrupt index or lock contention must not masquerade as a
		// clean worktree — surface the failure to the sheet.
		return nil, err
	}
	res.Files = files
	return res, nil
}

// requireGitRepo gates the mutating ops — checkout/commit/push/pull in a
// non-repo workspace is a client-visible 400, not a silent no-op.
func requireGitRepo(ctx context.Context, cwd string) error {
	out, _, err := gitStdout(ctx, 16<<10, "-C", cwd,
		"rev-parse", "--is-inside-work-tree")
	if err != nil || strings.TrimSpace(string(out)) != "true" {
		return errGitNotRepo
	}
	return nil
}

// gitDefaultBranch names the repo's default branch: origin/HEAD's target
// when a remote declares one, else whichever of main/master exists.
func gitDefaultBranch(ctx context.Context, cwd string) string {
	if out, _, err := gitStdout(ctx, 4<<10, "-C", cwd,
		"symbolic-ref", "--short", "-q", "refs/remotes/origin/HEAD"); err == nil {
		if s := strings.TrimPrefix(strings.TrimSpace(string(out)), "origin/"); s != "" {
			return s
		}
	}
	for _, b := range []string{"main", "master"} {
		if exec.CommandContext(ctx, "git", "-C", cwd,
			"show-ref", "--verify", "--quiet", "refs/heads/"+b).Run() == nil {
			return b
		}
	}
	// No conventional name: treat the checked-out branch as the default —
	// the commit guard errs on the visible side rather than missing a
	// commit straight onto a solo repo's principal branch.
	if out, _, err := gitStdout(ctx, 4<<10, "-C", cwd,
		"symbolic-ref", "--short", "-q", "HEAD"); err == nil {
		if s := strings.TrimSpace(string(out)); s != "" {
			return s
		}
	}
	return "main"
}

// gitStatusFiles merges `status --porcelain -z` rows with `diff --numstat
// -z` counts against HEAD (--cached on an unborn HEAD). Both run with the
// `.` pathspec, so a workspace rooted in a repo subdirectory stays
// confined to its subtree and paths print cwd-relative.
func gitStatusFiles(ctx context.Context, cwd string) ([]gitStatusFile, error) {
	raw, err := gitLines(ctx, "-C", cwd, "status",
		"--porcelain=v1", "-z", "--", ".")
	if err != nil {
		return nil, err
	}
	files := []gitStatusFile{}
	for i := 0; i < len(raw); i++ {
		e := raw[i]
		if len(e) < 4 {
			continue
		}
		xy, path := e[:2], e[3:]
		if strings.ContainsAny(xy, "RC") {
			i++ // renames/copies carry the source path as the next NUL entry
		}
		files = append(files, gitStatusFile{Path: path, Status: porcelainLetter(xy)})
	}

	// Numstat against HEAD (or the index when HEAD is unborn) fills the
	// +/− columns; `-z` rename rows read "<ins>\t<del>\t" + old + new.
	numArgs := []string{"-C", cwd, "diff", "--numstat", "-z"}
	if exec.CommandContext(ctx, "git", "-C", cwd,
		"rev-parse", "--verify", "-q", "HEAD").Run() == nil {
		numArgs = append(numArgs, "HEAD")
	} else {
		numArgs = append(numArgs, "--cached")
	}
	numArgs = append(numArgs, "--", ".")
	if ns, err := gitLines(ctx, numArgs...); err == nil {
		byPath := make(map[string]int, len(files))
		for i := range files {
			byPath[files[i].Path] = i
		}
		for i := 0; i < len(ns); i++ {
			parts := strings.SplitN(ns[i], "\t", 3)
			if len(parts) != 3 {
				continue
			}
			ins, _ := strconv.Atoi(parts[0])
			del, _ := strconv.Atoi(parts[1])
			path := parts[2]
			if path == "" && i+2 < len(ns) {
				path = ns[i+2] // rename: old then new; the new name is the row
				i += 2
			}
			if idx, ok := byPath[path]; ok {
				files[idx].Insertions = ins
				files[idx].Deletions = del
			}
		}
	}

	// Untracked files appear in no diff — their own line count stands in
	// for insertions, same all-add math untrackedSection uses.
	for i := range files {
		if files[i].Status == "?" && files[i].Insertions == 0 {
			files[i].Insertions = countFileLines(cwd, files[i].Path)
		}
	}
	return files, nil
}

// porcelainLetter folds a two-column XY status to the single letter the
// app renders: unmerged states win as U, "??" stays '?' (untracked), else
// the first real flag.
func porcelainLetter(xy string) string {
	if strings.ContainsRune(xy, 'U') || xy == "AA" || xy == "DD" {
		return "U"
	}
	if xy == "??" {
		return "?"
	}
	for _, c := range xy {
		if c != ' ' && c != '?' {
			return string(c)
		}
	}
	return "?"
}

// countFileLines is the numstat substitute for untracked files — the same
// bounded read untrackedSection caps at.
func countFileLines(cwd, rel string) int {
	f, err := os.Open(filepath.Join(cwd, rel))
	if err != nil {
		return 0
	}
	defer f.Close()
	// Cap+1: a multi-GB untracked file must not be fully buffered just to
	// count its lines (W8.2 review).
	data, err := io.ReadAll(io.LimitReader(f, int64(gitUntrackedMaxFile)+1))
	if err != nil || isBinaryContent(data) {
		return 0
	}
	if len(data) > gitUntrackedMaxFile {
		data = data[:gitUntrackedMaxFile]
	}
	n := bytes.Count(data, []byte{'\n'})
	if len(data) > 0 && data[len(data)-1] != '\n' {
		n++
	}
	return n
}

// sessionGitBranches lists the workspace's local branches + current.
func (h *Hub) sessionGitBranches(sid, cwdParam string) (*gitBranchesResult, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return nil, err
	}
	res := &gitBranchesResult{Branches: []string{}}
	res.DefaultBranch = gitDefaultBranch(ctx, root)
	if out, _, err := gitStdout(ctx, 4<<10, "-C", root,
		"symbolic-ref", "--short", "-q", "HEAD"); err == nil {
		res.Current = strings.TrimSpace(string(out))
	}
	if out, _, err := gitStdout(ctx, 1<<20, "-C", root,
		"branch", "--format=%(refname:short)"); err == nil {
		for _, b := range strings.Split(string(out), "\n") {
			if b = strings.TrimSpace(b); b != "" {
				res.Branches = append(res.Branches, b)
			}
		}
	}
	sort.Strings(res.Branches)
	return res, nil
}

// gitBranchNameOK is the ref-name gate — `check-ref-format --branch`
// rejects leading dashes, "..", control chars and friends before the name
// reaches `switch -c`. Validating a pre-existing name too is harmless.
func gitBranchNameOK(ctx context.Context, cwd, name string) bool {
	if name == "" || len(name) > 200 {
		return false
	}
	return exec.CommandContext(ctx, "git", "-C", cwd,
		"check-ref-format", "--branch", name).Run() == nil
}

// cleanGitPath validates a client-supplied repo-relative path (diff
// pathspec or `git add` file): slash-separated, never absolute, never a
// ".." segment, never a drive letter or flag-shaped name. "" and ". both
// mean the workspace root.
func cleanGitPath(p string) (string, bool) {
	p = strings.TrimSpace(filepath.ToSlash(p))
	if p == "" || p == "." {
		return ".", true
	}
	// `--` ends option parsing but NOT pathspec fnmatch — a literal `a*b`
	// filename would still sweep siblings, so glob metachars are rejected
	// outright (the app sends porcelain paths; none are ever legal globs).
	if strings.HasPrefix(p, "/") || strings.HasPrefix(p, "-") ||
		strings.ContainsRune(p, ':') || strings.ContainsAny(p, "*?[") {
		return "", false
	}
	for _, seg := range strings.Split(p, "/") {
		if seg == ".." {
			return "", false
		}
	}
	return p, true
}

// sessionGitDiffQuery serves GET /git/diff: mode=uncommitted (default) is
// the POST body mode over a validated pathspec; mode=branch diffs the
// merge-base with the default branch against the worktree — everything
// the branch introduces, committed or not.
func (h *Hub) sessionGitDiffQuery(sid, cwdParam, mode, pathspec string) (string, bool, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return "", false, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return "", false, err
	}
	if mode == "branch" {
		base, err := gitMergeBaseDefault(ctx, root)
		if err != nil {
			return "", false, err
		}
		return workspaceGitDiff(ctx, root, base, pathspec)
	}
	return workspaceGitDiff(ctx, root, "", pathspec)
}

// gitMergeBaseDefault finds `merge-base HEAD <default>`, trying the local
// default first then origin/<default> for feature-only clones.
func gitMergeBaseDefault(ctx context.Context, cwd string) (string, error) {
	def := gitDefaultBranch(ctx, cwd)
	for _, ref := range []string{def, "origin/" + def} {
		if exec.CommandContext(ctx, "git", "-C", cwd,
			"rev-parse", "--verify", "-q", ref).Run() != nil {
			continue
		}
		if out, _, err := gitStdout(ctx, 4<<10, "-C", cwd,
			"merge-base", "HEAD", ref); err == nil {
			if mb := strings.TrimSpace(string(out)); mb != "" {
				return mb, nil
			}
		}
	}
	return "", errGitNoBase
}

// sessionGitCheckout switches branches (git switch <name>) or creates one
// (switch -c). Returns the checked-out name.
func (h *Hub) sessionGitCheckout(sid, cwdParam, branch, createBranch string) (string, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return "", err
	}
	name := branch
	if createBranch != "" {
		name = createBranch
	}
	if !gitBranchNameOK(ctx, root, name) {
		return "", errGitBadRef
	}
	// `git switch` speaks branches only — a name colliding with a file
	// can't silently detach into pathspec mode the way checkout can.
	args := []string{"switch"}
	if createBranch != "" {
		args = append(args, "-c")
	}
	if _, err := gitOp(ctx, root, append(args, name)...); err != nil {
		return "", err
	}
	return name, nil
}

// sessionGitCommit stages the selected files (`add --` pathspec separator)
// then commits with the message as a single argv element — no quoting
// ever reaches a shell. A createBranch first lands a `switch -c` so the
// commit never touches the default branch.
func (h *Hub) sessionGitCommit(sid, cwdParam string, files []string,
	message, createBranch string) (branch, sha string, err error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return "", "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return "", "", err
	}
	if len(files) == 0 {
		return "", "", errGitNoFiles
	}
	if strings.TrimSpace(message) == "" {
		return "", "", errGitNoMsg
	}
	// Validate everything before the first side effect — a bad file in
	// `files` must not leave the workspace sitting on a new branch.
	// The byte cap keeps the add/commit argv under Windows' ~32 KiB
	// CreateProcess limit (review: 256 KiB bodies could spawn-fail).
	addArgs := []string{"add", "--"}
	addBytes := 0
	for _, f := range files {
		p, ok := cleanGitPath(f)
		if !ok || p == "." {
			return "", "", errGitBadPath
		}
		addBytes += len(p) + 1
		if addBytes > 24<<10 {
			return "", "", errGitTooMany
		}
		addArgs = append(addArgs, p)
	}
	if createBranch != "" {
		if !gitBranchNameOK(ctx, root, createBranch) {
			return "", "", errGitBadRef
		}
		if _, err := gitOp(ctx, root, "switch", "-c", createBranch); err != nil {
			return "", "", err
		}
	}
	if _, err := gitOp(ctx, root, addArgs...); err != nil {
		return "", "", err
	}
	// `commit -- <paths>` (not bare `commit -m`) — a staged-but-unselected
	// file must never ride into this commit, and on a subdirectory-bound
	// workspace it would also smuggle root-level staged paths past the
	// fs confinement (W8.2 quality review I1).
	commitArgs := append([]string{"commit", "-m", message, "--"},
		addArgs[2:]...)
	if _, err := gitOp(ctx, root, commitArgs...); err != nil {
		return "", "", err
	}
	if out, _, err := gitStdout(ctx, 4<<10, "-C", root,
		"rev-parse", "--short", "HEAD"); err == nil {
		sha = strings.TrimSpace(string(out))
	}
	if out, _, err := gitStdout(ctx, 4<<10, "-C", root,
		"symbolic-ref", "--short", "-q", "HEAD"); err == nil {
		branch = strings.TrimSpace(string(out))
	}
	return branch, sha, nil
}

// sessionGitPush pushes the current branch — `-u origin HEAD` when no
// upstream is set yet (the common first-push on a fresh feature branch).
// Returns git's own output tail for the sheet's confirmation line.
func (h *Hub) sessionGitPush(sid, cwdParam string) (string, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return "", err
	}
	args := []string{"push"}
	if exec.CommandContext(ctx, "git", "-C", root, "rev-parse",
		"--abbrev-ref", "--symbolic-full-name", "@{upstream}").Run() != nil {
		args = []string{"push", "-u", "origin", "HEAD"}
	}
	out, err := gitOp(ctx, root, args...)
	if err != nil {
		return "", err
	}
	return out, nil
}

// sessionGitPull fast-forward-merges the upstream — plain `git pull`
// could open a merge editor or write conflict state a phone UI can't
// resolve; a divergence error is the honest answer instead.
func (h *Hub) sessionGitPull(sid, cwdParam string) (string, error) {
	root, err := h.fsBrowseRoot(sid, cwdParam)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), gitOpTimeout)
	defer cancel()
	if err := requireGitRepo(ctx, root); err != nil {
		return "", err
	}
	out, err := gitOp(ctx, root, "pull", "--ff-only")
	if err != nil {
		return "", err
	}
	return out, nil
}

// gitOp runs one mutating git command inside cwd with stdout+stderr
// merged into a capped confirmation text. On failure the sanitized text
// becomes the error — checkout's "would be overwritten" and push's auth
// failures are exactly what the sheet must show; raw absolute paths and
// URL-embedded credentials get scrubbed first.
func gitOp(ctx context.Context, cwd string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = cwd
	cmd.Env = gitOpEnv
	var buf bytes.Buffer
	cmd.Stdout = &buf
	cmd.Stderr = &buf
	err := cmd.Run()
	out := buf.String()
	if len(out) > gitOpMaxOutput {
		out = out[:gitOpMaxOutput] + "…"
	}
	if err != nil {
		msg := sanitizeGitOutput(out, cwd)
		if msg == "" {
			msg = "git command failed"
		}
		return "", errors.New(msg)
	}
	return strings.TrimSpace(sanitizeGitOutput(out, cwd)), nil
}

// sanitizeGitOutput scrubs the workspace's absolute path and any
// credentials embedded in remote URLs before git's output rides the wire.
func sanitizeGitOutput(s, cwd string) string {
	s = strings.ReplaceAll(s, cwd+string(filepath.Separator), "")
	s = strings.ReplaceAll(s, cwd, "")
	// Windows: git echoes some paths forward-slashed (C:/x/y) — scrub that
	// rendering of the same workspace too or it survives into the client.
	if sl := filepath.ToSlash(cwd); sl != cwd {
		s = strings.ReplaceAll(s, sl+"/", "")
		s = strings.ReplaceAll(s, sl, "")
	}
	var b strings.Builder
	for {
		i := strings.Index(s, "://")
		if i < 0 {
			b.WriteString(s)
			return b.String()
		}
		rest := s[i+3:]
		// The authority component ends at the first '/', whitespace or quote.
		end := len(rest)
		for j, c := range rest {
			if c == '/' || c == ' ' || c == '\n' || c == '\t' ||
				c == '\'' || c == '"' {
				end = j
				break
			}
		}
		if at := strings.IndexByte(rest[:end], '@'); at >= 0 {
			rest = rest[at+1:] // user[:pass]@ dropped, host kept
		}
		b.WriteString(s[:i+3])
		s = rest
	}
}

// ---------------------------------------------------------------- rpc ----

// rpcHead pulls the envelope fields the hub needs: id, method,
// params.sessionId, plus the raw result/error of responses.
type rpcHead struct {
	ID     json.RawMessage `json:"id"`
	Method string          `json:"method"`
	Params struct {
		SessionID string `json:"sessionId"`
		Cwd       string `json:"cwd"` // session/new|load workspace root
		// _meta carries the _devingo spawn profile (agentType /
		// refusalFallback) on session/new|load — read by frameProcKeyLocked.
		Meta json.RawMessage `json:"_meta"`
		// session/prompt content blocks — scanned only for the
		// userShellCommand marker, which doesn't count toward running.
		Prompt []struct {
			Meta struct {
				UserShellCommand bool `json:"cognition.ai/userShellCommand"`
			} `json:"_meta"`
		} `json:"prompt"`
	} `json:"params"`
	Result json.RawMessage `json:"result"`
	Error  json.RawMessage `json:"error"`
}

// rpcParse extracts the routing envelope; ok is false for malformed JSON
// (Unmarshal can fill a partial head on bad input — those frames must not
// be forwarded or routed).
func rpcParse(line []byte) (rpcHead, bool) {
	var h rpcHead
	if err := json.Unmarshal(line, &h); err != nil {
		return rpcHead{}, false
	}
	return h, true
}
