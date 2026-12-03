package main

import (
	"bytes"
	"debug/elf"
	"encoding/binary"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func note(name string, typ uint32, desc []byte) []byte {
	var b bytes.Buffer
	n := append([]byte(name), 0)
	binary.Write(&b, binary.LittleEndian, uint32(len(n)))
	binary.Write(&b, binary.LittleEndian, uint32(len(desc)))
	binary.Write(&b, binary.LittleEndian, typ)
	b.Write(n)
	b.Write(make([]byte, align4(uint64(len(n)))-uint64(len(n))))
	b.Write(desc)
	b.Write(make([]byte, align4(uint64(len(desc)))-uint64(len(desc))))
	return b.Bytes()
}

func TestParseBuildIDNote(t *testing.T) {
	id := []byte{0x55, 0xfc, 0xa3, 0xa9, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}
	d := append(note("Go", 4, []byte("not the GNU one")), note("GNU", ntGNUBuildID, id)...)
	got, err := parseBuildIDNote(d, binary.LittleEndian)
	if err != nil || got != "55fca3a90102030405060708090a0b0c0d0e0f10" {
		t.Fatalf("parseBuildIDNote = %q, %v", got, err)
	}
	if _, err := parseBuildIDNote(note("GNU", 1, id), binary.LittleEndian); err == nil {
		t.Fatal("a note of another type was taken for the build-id")
	}
	if _, err := parseBuildIDNote(d[:len(d)-4], binary.LittleEndian); err == nil {
		t.Fatal("a truncated note was accepted")
	}
}

func TestReadRela(t *testing.T) {
	var rela64 bytes.Buffer
	for _, e := range [][3]uint64{
		{0x1000, elf.R_INFO(0, uint32(elf.R_X86_64_RELATIVE)), 0xba0598},
		{0x1008, elf.R_INFO(7, uint32(elf.R_X86_64_GLOB_DAT)), 0x42}, // not RELATIVE: skipped
		{0x1010, elf.R_INFO(0, uint32(elf.R_X86_64_RELATIVE)), 0x2644e00},
	} {
		binary.Write(&rela64, binary.LittleEndian, e)
	}
	got := map[uint64]uint64{}
	readRela(rela64.Bytes(), elf.ELFCLASS64, binary.LittleEndian, uint32(elf.R_X86_64_RELATIVE), got)
	if len(got) != 2 || got[0x1000] != 0xba0598 || got[0x1010] != 0x2644e00 {
		t.Fatalf("64-bit RELA: %#v", got)
	}

	var rela32 bytes.Buffer
	binary.Write(&rela32, binary.LittleEndian, [3]uint32{0x2000, elf.R_INFO32(0, uint32(elf.R_ARM_RELATIVE)), 0x5bbaf8})
	binary.Write(&rela32, binary.LittleEndian, [3]uint32{0x2004, elf.R_INFO32(3, uint32(elf.R_ARM_ABS32)), 9})
	got = map[uint64]uint64{}
	readRela(rela32.Bytes(), elf.ELFCLASS32, binary.LittleEndian, uint32(elf.R_ARM_RELATIVE), got)
	if len(got) != 1 || got[0x2000] != 0x5bbaf8 {
		t.Fatalf("32-bit RELA: %#v", got)
	}
}

func TestCheckModuledata(t *testing.T) {
	const md, textLo, textHi = 0x5000, 0x2644d80, 0x4eed000
	img := func(ptr uint64, minpc, maxpc, text, etext uint64) *image {
		return &image{
			f:   &elf.File{FileHeader: elf.FileHeader{ByteOrder: binary.LittleEndian}},
			ptr: ptr,
			addend: map[uint64]uint64{
				md + mdMinPC*ptr: minpc, md + mdMaxPC*ptr: maxpc, md + mdText*ptr: text, md + mdEText*ptr: etext,
			},
		}
	}
	for _, ptr := range []uint64{4, 8} {
		if text, ok := checkModuledata(img(ptr, 0x2644e00, 0x4eec000, 0x2644e00, 0x4eec100), md, textLo, textHi); !ok || text != 0x2644e00 {
			t.Errorf("ptr %d: valid moduledata rejected: %#x %v", ptr, text, ok)
		}
	}
	bad := map[string]*image{
		"text before .text": img(8, 0x2644e00, 0x4eec000, 0x2644d00, 0x4eec100),
		"minpc before text": img(8, 0x2644d90, 0x4eec000, 0x2644e00, 0x4eec100),
		"maxpc after etext": img(8, 0x2644e00, 0x4eec200, 0x2644e00, 0x4eec100),
		"etext after .text": img(8, 0x2644e00, 0x4eec000, 0x2644e00, 0x4eee000),
		"all zero":          img(4, 0, 0, 0, 0),
	}
	for name, i := range bad {
		if text, ok := checkModuledata(i, md, textLo, textHi); ok {
			t.Errorf("%s: accepted, text %#x", name, text)
		}
	}
	// a word that is neither relocated nor in a section: no moduledata
	missing := img(8, 1, 2, 3, 4)
	delete(missing.addend, md+mdText*8)
	if _, ok := checkModuledata(missing, md, textLo, textHi); ok {
		t.Error("a moduledata with an unreadable word was accepted")
	}
}

// TestBuildCShared links a small Go c-shared library the way the core is linked (external linker, C code before Go's
// text) and checks Build against the symbol table the unstripped library still has: the base must be runtime.text and
// function starts must match their symbols. Skipped without cgo.
func TestBuildCShared(t *testing.T) {
	if testing.Short() {
		t.Skip("short")
	}
	if runtime.GOOS != "linux" && runtime.GOOS != "android" {
		t.Skip("the host does not link ELF libraries")
	}
	gobin := filepath.Join(os.Getenv("GOROOT"), "bin", "go")
	if _, err := os.Stat(gobin); err != nil {
		gobin = "go"
	}
	if out, err := exec.Command(gobin, "env", "CGO_ENABLED").Output(); err != nil || strings.TrimSpace(string(out)) != "1" {
		t.Skip("cgo is off")
	}
	dir := t.TempDir()
	src := `package main

import "C"

//export Probe
func Probe(n C.int) C.int { return C.int(len(make([]byte, int(n)))) }

func main() {}
`
	if err := os.WriteFile(filepath.Join(dir, "lib.go"), []byte(src), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "go.mod"), []byte("module probe\n\ngo 1.27\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	so := filepath.Join(dir, "libprobe.so")
	cmd := exec.Command(gobin, "build", "-buildmode=c-shared", "-trimpath", "-ldflags=-linkmode=external", "-o", so, ".")
	cmd.Dir = dir
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Skipf("cannot link a c-shared library here: %v\n%s", err, out)
	}
	f, err := elf.Open(so)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	syms, err := f.Symbols()
	if err != nil {
		t.Fatal(err)
	}
	addr := map[string]uint64{}
	for _, s := range syms {
		addr[s.Name] = s.Value
	}
	if f.Section(".note.gnu.build-id") == nil {
		t.Skip("the C linker wrote no GNU build-id")
	}
	x, err := Build(f)
	if err != nil {
		t.Fatal(err)
	}
	if x.Text != addr["runtime.text"] {
		t.Fatalf("Text %#x, runtime.text symbol %#x", x.Text, addr["runtime.text"])
	}
	if f.Section(".text").Addr == x.Text {
		t.Logf("note: .text starts at runtime.text here, the shift case is covered only by real libraries")
	}
	for _, name := range []string{"runtime.raise", "runtime.main", "main.Probe", "runtime.goexit"} {
		want, ok := addr[name]
		if !ok {
			continue
		}
		fn, ok := x.Lookup(want + 1)
		if !ok || fn.Name != name || fn.Start != want {
			t.Errorf("Lookup(%s+1) = %+v, want start %#x", name, fn, want)
		}
	}
	var b bytes.Buffer
	if err := x.Write(&b); err != nil {
		t.Fatal(err)
	}
	if _, err := Parse(&b); err != nil {
		t.Fatalf("Parse(Write(Build)): %v", err)
	}
	var id bytes.Buffer
	if err := run([]string{"-build-id", "-abi", x.ABI, so}, &id); err != nil || id.String() != x.BuildID+"\n" {
		t.Fatalf("-build-id printed %q, %v; want %s", id.String(), err, x.BuildID)
	}
	if err := run([]string{"-build-id", "-abi", "not-" + x.ABI, so}, &bytes.Buffer{}); err == nil {
		t.Fatal("-build-id accepted another ABI")
	}
}

// TestBuildRealLibraries runs on the libthrone.so files listed in GOSYMINDEX_TEST_SO (paths separated by the OS list
// separator), e.g. unzipped from a release APK.
func TestBuildRealLibraries(t *testing.T) {
	list := os.Getenv("GOSYMINDEX_TEST_SO")
	if list == "" {
		t.Skip("GOSYMINDEX_TEST_SO is not set")
	}
	for _, path := range filepath.SplitList(list) {
		f, err := elf.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		x, err := Build(f)
		f.Close()
		if err != nil {
			t.Fatalf("%s: %v", path, err)
		}
		var raise *Func
		for i := range x.Funcs {
			if x.Funcs[i].Name == "runtime.raise" {
				raise = &x.Funcs[i]
			}
		}
		if raise == nil {
			t.Fatalf("%s: no runtime.raise", path)
		}
		mid := raise.Start + (raise.End-raise.Start)/2
		if fn, ok := x.Lookup(mid); !ok || fn.Name != "runtime.raise" {
			t.Fatalf("%s: Lookup(%#x) = %+v", path, mid, fn)
		}
		t.Logf("%s: build-id %s abi %s text %#x, %d functions, runtime.raise [%#x, %#x)",
			filepath.Base(path), x.BuildID, x.ABI, x.Text, len(x.Funcs), raise.Start, raise.End)
	}
}
