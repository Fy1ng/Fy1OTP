package hub

import (
	"encoding/json"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	writeWait      = 10 * time.Second
	pongWait       = 65 * time.Second
	sendBufferSize = 64
)

// Event is the canonical WebSocket envelope sent by the server.
type Event struct {
	Type       string    `json:"type"`
	Seq        uint64    `json:"seq,omitempty"`
	Data       any       `json:"data,omitempty"`
	ServerTime time.Time `json:"serverTime,omitempty"`
}

// Client represents one connected WebSocket subscriber.
type Client struct {
	hub        *Hub
	conn       *websocket.Conn
	send       chan []byte
	snapshotAt uint64
	isLoopback bool
	closeOnce  sync.Once
}

// Hub owns the global monotonic event sequence number and serializes all state mutations
// with WebSocket broadcasting and snapshot registration so events are strictly ordered.
type Hub struct {
	mu      sync.Mutex
	seq     uint64
	clients map[*Client]struct{}
	closed  bool
}

// New creates a new Hub.
func New() *Hub {
	return &Hub{
		clients: make(map[*Client]struct{}),
	}
}

// Seq returns the current monotonic broadcast sequence number.
func (h *Hub) Seq() uint64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.seq
}

// ReadAtSeq runs fn under the hub lock so HTTP snapshot reads are atomic with Publish seq increments.
func (h *Hub) ReadAtSeq(fn func(seq uint64)) {
	h.mu.Lock()
	defer h.mu.Unlock()
	fn(h.seq)
}

// RegisterAndSnapshot registers the client under the hub lock while taking a consistent snapshot
// at exact h.seq so no broadcast event with seq > snapshotSeq is dropped or reordered.
func (h *Hub) RegisterAndSnapshot(conn *websocket.Conn, snapshotFn func(seq uint64) any) (*Client, bool) {
	return h.RegisterAndSnapshotIf(conn, nil, snapshotFn)
}

// RegisterAndSnapshotIf atomically validates checkFn under the hub lock before registering conn
// and emitting the initial snapshot, preventing stale upgraded connections from registering after
// a concurrent DisconnectAll (e.g., auth secret rotation).
func (h *Hub) RegisterAndSnapshotIf(conn *websocket.Conn, checkFn func() bool, snapshotFn func(seq uint64) any) (*Client, bool) {
	return h.RegisterAndSnapshotWithPeer(conn, true, checkFn, snapshotFn)
}

// RegisterAndSnapshotWithPeer registers conn along with whether its TCP peer is local loopback,
// enabling selective eviction of external LAN WebSocket subscribers when LAN listening is turned off.
func (h *Hub) RegisterAndSnapshotWithPeer(conn *websocket.Conn, isLoopback bool, checkFn func() bool, snapshotFn func(seq uint64) any) (*Client, bool) {
	c := &Client{
		hub:        h,
		conn:       conn,
		send:       make(chan []byte, sendBufferSize),
		isLoopback: isLoopback,
	}

	h.mu.Lock()
	if h.closed || (checkFn != nil && !checkFn()) {
		h.mu.Unlock()
		_ = conn.Close()
		return nil, false
	}
	seq := h.seq
	payload := snapshotFn(seq)
	c.snapshotAt = seq
	snapBytes, err := json.Marshal(Event{
		Type:       "snapshot",
		Seq:        seq,
		Data:       payload,
		ServerTime: time.Now().UTC(),
	})
	if err != nil {
		h.mu.Unlock()
		_ = conn.Close()
		return nil, false
	}
	c.send <- snapBytes
	h.clients[c] = struct{}{}
	h.mu.Unlock()

	go c.writePump()
	go c.readPump()
	return c, true
}

// Publish atomically executes mutateFn under the hub lock, assigns the next strictly monotonic
// sequence number if shouldBroadcast is true, and enqueues the event to all subscribers in exact order.
func (h *Hub) Publish(mutateFn func() (ev Event, shouldBroadcast bool)) uint64 {
	h.mu.Lock()
	defer h.mu.Unlock()

	ev, shouldBroadcast := mutateFn()
	if !shouldBroadcast || h.closed {
		return h.seq
	}
	h.seq++
	ev.Seq = h.seq
	if ev.ServerTime.IsZero() {
		ev.ServerTime = time.Now().UTC()
	}
	h.fanoutLocked(ev)
	return h.seq
}

// Broadcast assigns the next strictly monotonic sequence number and fans out ev to all subscribers.
func (h *Hub) Broadcast(ev Event) uint64 {
	return h.Publish(func() (Event, bool) {
		return ev, true
	})
}

func (h *Hub) fanoutLocked(ev Event) {
	data, err := json.Marshal(ev)
	if err != nil {
		return
	}
	for c := range h.clients {
		if ev.Seq > 0 && ev.Seq <= c.snapshotAt {
			continue
		}
		select {
		case c.send <- data:
		default:
			// Slow consumer: drop and close so it reconnects with a fresh snapshot.
			delete(h.clients, c)
			c.close()
		}
	}
}

// DisconnectAll disconnects all current WebSocket clients (e.g., on sharedSecret rotation)
// without permanently closing the Hub.
func (h *Hub) DisconnectAll() {
	h.mu.Lock()
	clients := make([]*Client, 0, len(h.clients))
	for c := range h.clients {
		clients = append(clients, c)
		delete(h.clients, c)
	}
	h.mu.Unlock()

	for _, c := range clients {
		c.close()
	}
}

// DisconnectNonLoopback evicts all active non-loopback WebSocket subscribers (used when narrowing
// runtime listener scope from LAN back to 127.0.0.1 loopback without restarting Core).
func (h *Hub) DisconnectNonLoopback() {
	h.mu.Lock()
	clients := make([]*Client, 0, len(h.clients))
	for c := range h.clients {
		if !c.isLoopback {
			clients = append(clients, c)
			delete(h.clients, c)
		}
	}
	h.mu.Unlock()

	for _, c := range clients {
		c.close()
	}
}

// Close permanently shuts down the Hub and closes every active WebSocket connection
// so http.Server.Shutdown never hangs waiting on upgraded sockets.
func (h *Hub) Close() {
	h.mu.Lock()
	h.closed = true
	clients := make([]*Client, 0, len(h.clients))
	for c := range h.clients {
		clients = append(clients, c)
		delete(h.clients, c)
	}
	h.mu.Unlock()

	for _, c := range clients {
		c.close()
	}
}

// ClientCount returns the number of currently connected WebSocket subscribers.
func (h *Hub) ClientCount() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.clients)
}

func (h *Hub) unregister(c *Client) {
	h.mu.Lock()
	if _, ok := h.clients[c]; ok {
		delete(h.clients, c)
	}
	h.mu.Unlock()
	c.close()
}

func (c *Client) close() {
	c.closeOnce.Do(func() {
		close(c.send)
		_ = c.conn.Close()
	})
}

func (c *Client) writePump() {
	defer c.hub.unregister(c)
	for msg := range c.send {
		_ = c.conn.SetWriteDeadline(time.Now().Add(writeWait))
		if err := c.conn.WriteMessage(websocket.TextMessage, msg); err != nil {
			return
		}
	}
}

func (c *Client) readPump() {
	defer c.hub.unregister(c)
	c.conn.SetReadLimit(4096)
	_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))
	c.conn.SetPongHandler(func(string) error {
		_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))
		return nil
	})

	for {
		_, payload, err := c.conn.ReadMessage()
		if err != nil {
			return
		}
		_ = c.conn.SetReadDeadline(time.Now().Add(pongWait))

		var req struct {
			Type string `json:"type"`
		}
		if json.Unmarshal(payload, &req) == nil && req.Type == "ping" {
			pong, _ := json.Marshal(Event{
				Type:       "pong",
				ServerTime: time.Now().UTC(),
			})
			c.hub.mu.Lock()
			_, stillAlive := c.hub.clients[c]
			if stillAlive {
				select {
				case c.send <- pong:
				default:
				}
			}
			c.hub.mu.Unlock()
		}
	}
}
