// Throwaway research probe for FolkiDevv/Crown#76 (never merge, never ship): build-core.sh copies this file into
// core/mobile of throneproj/Throne before gomobile bind. It makes the core panic on demand and reports what a
// crash reporter would see: where fd 2 points, the runtime's own frame names and the PCs behind them.
package mobile

import (
	"fmt"
	"os"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"time"
)

// ProbePanic panics the core. mode is a comma list:
//
//	crashfile        debug.SetCrashOutput to crashPath first
//	traceback=<lvl>  debug.SetTraceback(lvl) (none, single, all, system, crash)
//	goroutines=<n>   park n extra goroutines first (a long GOTRACEBACK=all report)
//	depth=<n>        recurse n frames before the panic (a long single-goroutine trace)
//	nil              a nil pointer dereference (runtime error, SIGSEGV turned into a panic) instead of panic(string)
//	fatal            a runtime throw ("fatal error: sync: unlock of unlocked mutex") instead of a panic
//	sync             panic on the calling (Java) thread inside the gomobile call; default: a new goroutine after 300 ms
//	stderr=<n>       write n numbered marker lines to os.Stderr first
func ProbePanic(mode string, crashPath string) error {
	opts := map[string]string{}
	for _, part := range strings.Split(mode, ",") {
		if part = strings.TrimSpace(part); part == "" {
			continue
		}
		key, value, _ := strings.Cut(part, "=")
		opts[key] = value
	}
	if _, ok := opts["crashfile"]; ok {
		f, err := os.OpenFile(crashPath, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
		if err != nil {
			return err
		}
		if err := debug.SetCrashOutput(f, debug.CrashOptions{}); err != nil {
			return err
		}
		f.Close() // SetCrashOutput keeps its own dup
	}
	if level, ok := opts["traceback"]; ok {
		debug.SetTraceback(level)
	}
	if n, _ := strconv.Atoi(opts["goroutines"]); n > 0 {
		block := make(chan struct{})
		for i := 0; i < n; i++ {
			go probeParked(block)
		}
	}
	if n, _ := strconv.Atoi(opts["stderr"]); n > 0 {
		for i := 0; i < n; i++ {
			fmt.Fprintf(os.Stderr, "crown-probe stderr line %d\n", i)
		}
	}
	depth, _ := strconv.Atoi(opts["depth"])
	_, useNil := opts["nil"]
	_, probeFatal = opts["fatal"]
	if _, ok := opts["sync"]; ok {
		probeDeep(depth, useNil)
		return nil
	}
	go func() {
		time.Sleep(300 * time.Millisecond)
		probeDeep(depth, useNil)
	}()
	return nil
}

type probeNode struct{ next *probeNode }

var probeFatal bool

//go:noinline
func probeParked(block chan struct{}) { <-block }

//go:noinline
func probeDeep(n int, useNil bool) int {
	if n > 0 {
		return probeDeep(n-1, useNil) + 1
	}
	if useNil {
		var p *probeNode
		return probeLen(p.next)
	}
	if probeFatal {
		var mu sync.Mutex
		mu.Unlock() // fatal error: sync: unlock of unlocked mutex (runtime throw, not a panic)
	}
	panic("crown probe: deliberate panic")
}

//go:noinline
func probeLen(p *probeNode) int {
	if p == nil {
		return 0
	}
	return 1
}

// ProbeSymbols reports what the runtime knows about a few live frames (absolute PC, function, file:line), the
// libthrone.so mappings of this process and where fd 1/2 point, so the host can check rel_pc symbolization.
func ProbeSymbols() string {
	var b strings.Builder
	for _, fd := range []string{"0", "1", "2"} {
		target, err := os.Readlink("/proc/self/fd/" + fd)
		fmt.Fprintf(&b, "fd%s -> %s %v\n", fd, target, err)
	}
	fmt.Fprintf(&b, "GOTRACEBACK=%q go=%s\n", os.Getenv("GOTRACEBACK"), runtime.Version())
	probeFrames(&b)
	maps, err := os.ReadFile("/proc/self/maps")
	if err != nil {
		fmt.Fprintf(&b, "maps: %v\n", err)
	}
	for _, line := range strings.Split(string(maps), "\n") {
		if strings.Contains(line, "libthrone") {
			fmt.Fprintf(&b, "map %s\n", line)
		}
	}
	return b.String()
}

//go:noinline
func probeFrames(b *strings.Builder) {
	pcs := make([]uintptr, 8)
	n := runtime.Callers(0, pcs)
	frames := runtime.CallersFrames(pcs[:n])
	for {
		frame, more := frames.Next()
		fmt.Fprintf(b, "frame pc=0x%x func=%s file=%s:%d\n", frame.PC, frame.Function, frame.File, frame.Line)
		if !more {
			break
		}
	}
}
