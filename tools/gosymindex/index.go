package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

// FormatVersion is the second word of the header line. Raise it on any change the backend parser must know about.
const FormatVersion = 1

// Index is the function index of one libthrone.so: the key the backend stores it under (BuildID), the ABI it was built
// for, the base of the pclntab function offsets (Text, runtime.moduledata.text) and the functions sorted by Start.
//
// All addresses are ELF virtual addresses of the library, the same numbers as debuggerd's rel_pc of a frame in it.
type Index struct {
	BuildID string
	ABI     string
	Text    uint64
	Funcs   []Func
}

// Func is one function: the addresses in [Start, End) belong to Name.
type Func struct {
	Start, End uint64
	Name       string
}

var (
	buildIDPattern = regexp.MustCompile(`^[0-9a-f]{16,64}$`) // openapi.yaml, /v1/upload/symbols/{build_id}
	abiPattern     = regexp.MustCompile(`^[a-z0-9_-]+$`)     // openapi.yaml, Crown-Build-Ids
)

// Write writes the index as text:
//
//	gosymindex 1 build-id=<hex> abi=<abi> text=<hex>
//	<start hex> <end hex> <function name>
//	...
//
// Hex numbers are lowercase without 0x. The name is the rest of the line after the second space: Go names of generic
// instantiations may contain spaces ("pkg.F[go.shape.struct { a int }]"). Lines end with "\n".
func (x *Index) Write(w io.Writer) error {
	if err := x.validate(); err != nil {
		return err
	}
	bw := bufio.NewWriter(w)
	fmt.Fprintf(bw, "gosymindex %d build-id=%s abi=%s text=%x\n", FormatVersion, x.BuildID, x.ABI, x.Text)
	for _, f := range x.Funcs {
		fmt.Fprintf(bw, "%x %x %s\n", f.Start, f.End, f.Name)
	}
	return bw.Flush()
}

// Parse reads an index written by Write and checks it the way the backend must: the header, hex fields, non-empty
// names and functions sorted by Start that do not overlap.
func Parse(r io.Reader) (*Index, error) {
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 64*1024), 1<<20)
	sc.Split(scanLF)
	if !sc.Scan() {
		if err := sc.Err(); err != nil {
			return nil, err
		}
		return nil, fmt.Errorf("empty index")
	}
	x, err := parseHeader(sc.Text())
	if err != nil {
		return nil, err
	}
	for line := 2; sc.Scan(); line++ {
		f, err := parseFunc(sc.Text())
		if err != nil {
			return nil, fmt.Errorf("line %d: %w", line, err)
		}
		x.Funcs = append(x.Funcs, f)
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	if err := x.validate(); err != nil {
		return nil, err
	}
	return x, nil
}

func parseHeader(line string) (*Index, error) {
	fields := strings.Split(line, " ")
	if len(fields) != 5 || fields[0] != "gosymindex" {
		return nil, fmt.Errorf("not a gosymindex header: %q", line)
	}
	if fields[1] != strconv.Itoa(FormatVersion) {
		return nil, fmt.Errorf("unsupported gosymindex format %q", fields[1])
	}
	values := map[string]string{}
	for i, key := range []string{"build-id", "abi", "text"} {
		v, ok := strings.CutPrefix(fields[2+i], key+"=")
		if !ok {
			return nil, fmt.Errorf("header field %d is not %s=: %q", 3+i, key, fields[2+i])
		}
		values[key] = v
	}
	text, err := parseHex(values["text"])
	if err != nil {
		return nil, fmt.Errorf("header text: %w", err)
	}
	return &Index{BuildID: values["build-id"], ABI: values["abi"], Text: text}, nil
}

func parseFunc(line string) (Func, error) {
	fields := strings.SplitN(line, " ", 3)
	if len(fields) != 3 {
		return Func{}, fmt.Errorf("want \"start end name\", got %q", line)
	}
	start, err := parseHex(fields[0])
	if err != nil {
		return Func{}, err
	}
	end, err := parseHex(fields[1])
	if err != nil {
		return Func{}, err
	}
	return Func{Start: start, End: end, Name: fields[2]}, nil
}

// parseHex takes only the form Write produces: lowercase hex digits, no 0x, no sign, no leading zeros but for "0".
func parseHex(s string) (uint64, error) {
	if s == "" || strings.TrimLeft(s, "0123456789abcdef") != "" || (len(s) > 1 && s[0] == '0') {
		return 0, fmt.Errorf("bad hex number %q", s)
	}
	return strconv.ParseUint(s, 16, 64)
}

func (x *Index) validate() error {
	if !buildIDPattern.MatchString(x.BuildID) {
		return fmt.Errorf("bad build-id %q", x.BuildID)
	}
	if !abiPattern.MatchString(x.ABI) {
		return fmt.Errorf("bad abi %q", x.ABI)
	}
	if len(x.Funcs) == 0 {
		return fmt.Errorf("no functions")
	}
	for i, f := range x.Funcs {
		if f.Name == "" || strings.ContainsAny(f.Name, "\n\r") {
			return fmt.Errorf("function at %x: bad name %q", f.Start, f.Name)
		}
		if f.End <= f.Start {
			return fmt.Errorf("function %s: end %x not after start %x", f.Name, f.End, f.Start)
		}
		if i > 0 && f.Start < x.Funcs[i-1].End {
			return fmt.Errorf("function %s at %x overlaps or precedes %s", f.Name, f.Start, x.Funcs[i-1].Name)
		}
	}
	return nil
}

// Lookup returns the function that holds pc, or false when pc falls between or outside the functions.
func (x *Index) Lookup(pc uint64) (Func, bool) {
	i := sort.Search(len(x.Funcs), func(i int) bool { return x.Funcs[i].End > pc })
	if i < len(x.Funcs) && x.Funcs[i].Start <= pc {
		return x.Funcs[i], true
	}
	return Func{}, false
}

// scanLF splits lines at "\n" only. bufio.ScanLines would also drop a "\r" before it, and an index with CRLF line ends
// is not one Write produced.
func scanLF(data []byte, atEOF bool) (int, []byte, error) {
	if i := bytes.IndexByte(data, '\n'); i >= 0 {
		return i + 1, data[:i], nil
	}
	if atEOF && len(data) > 0 {
		return len(data), data, nil
	}
	return 0, nil, nil
}
