package main

import (
	"bytes"
	"reflect"
	"strings"
	"testing"
)

const testBuildID = "55fca3a90011223344556677889900aabbccddee"

func sampleIndex() *Index {
	return &Index{
		BuildID: testBuildID,
		ABI:     "x86_64",
		Text:    0x2644e00,
		Funcs: []Func{
			{Start: 0x2644e00, End: 0x2644e40, Name: "internal/abi.(*Type).Kind"},
			{Start: 0x2644e40, End: 0x2644f00, Name: "runtime.raise"},
			{Start: 0x2645000, End: 0x2645100, Name: "pkg.F[go.shape.struct { a int }]"},
		},
	}
}

func TestWriteFormat(t *testing.T) {
	var b bytes.Buffer
	if err := sampleIndex().Write(&b); err != nil {
		t.Fatal(err)
	}
	want := "gosymindex 1 build-id=" + testBuildID + " abi=x86_64 text=2644e00\n" +
		"2644e00 2644e40 internal/abi.(*Type).Kind\n" +
		"2644e40 2644f00 runtime.raise\n" +
		"2645000 2645100 pkg.F[go.shape.struct { a int }]\n"
	if b.String() != want {
		t.Fatalf("Write:\n%s\nwant:\n%s", b.String(), want)
	}
}

func TestParseRoundTrip(t *testing.T) {
	var b bytes.Buffer
	if err := sampleIndex().Write(&b); err != nil {
		t.Fatal(err)
	}
	got, err := Parse(&b)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(got, sampleIndex()) {
		t.Fatalf("Parse(Write(x)) = %+v, want %+v", got, sampleIndex())
	}
}

func TestParseRejects(t *testing.T) {
	header := "gosymindex 1 build-id=" + testBuildID + " abi=x86_64 text=10\n"
	cases := map[string]string{
		"empty":            "",
		"no functions":     header,
		"other magic":      "symindex 1 build-id=" + testBuildID + " abi=x86_64 text=10\n10 20 f\n",
		"newer format":     "gosymindex 2 build-id=" + testBuildID + " abi=x86_64 text=10\n10 20 f\n",
		"missing build-id": "gosymindex 1 abi=x86_64 text=10 x=y\n10 20 f\n",
		"short build-id":   "gosymindex 1 build-id=abc abi=x86_64 text=10\n10 20 f\n",
		"upper build-id":   "gosymindex 1 build-id=" + strings.ToUpper(testBuildID) + " abi=x86_64 text=10\n10 20 f\n",
		"bad abi":          "gosymindex 1 build-id=" + testBuildID + " abi=X86 text=10\n10 20 f\n",
		"no text":          "gosymindex 1 build-id=" + testBuildID + " abi=x86_64 base=10\n10 20 f\n",
		"fields reordered": "gosymindex 1 abi=x86_64 text=10 build-id=" + testBuildID + "\n10 20 f\n",
		"0x prefix":        header + "0x10 20 f\n",
		"upper hex":        header + "1A 20 f\n",
		"leading zero":     header + "010 20 f\n",
		"two fields":       header + "10 20\n",
		"empty name":       header + "10 20 \n",
		"end before start": header + "20 10 f\n",
		"empty range":      header + "10 10 f\n",
		"overlap":          header + "10 20 f\n18 30 g\n",
		"unsorted":         header + "30 40 g\n10 20 f\n",
		"crlf":             header + "10 20 f\r\n",
	}
	for name, in := range cases {
		if x, err := Parse(strings.NewReader(in)); err == nil {
			t.Errorf("%s: Parse accepted %q as %+v", name, in, x)
		}
	}
}

func TestParseAcceptsZeroAndTouchingRanges(t *testing.T) {
	in := "gosymindex 1 build-id=" + testBuildID + " abi=armeabi-v7a text=0\n0 10 a\n10 20 b c\n"
	x, err := Parse(strings.NewReader(in))
	if err != nil {
		t.Fatal(err)
	}
	if x.Text != 0 || len(x.Funcs) != 2 || x.Funcs[1].Name != "b c" {
		t.Fatalf("got %+v", x)
	}
}

func TestLookup(t *testing.T) {
	x := sampleIndex()
	cases := []struct {
		pc   uint64
		want string
	}{
		{0x2644dff, ""}, // before the first function
		{0x2644e00, "internal/abi.(*Type).Kind"},
		{0x2644e3f, "internal/abi.(*Type).Kind"},
		{0x2644e40, "runtime.raise"}, // End is exclusive
		{0x2644eff, "runtime.raise"},
		{0x2644f00, ""}, // gap
		{0x2644fff, ""},
		{0x2645080, "pkg.F[go.shape.struct { a int }]"},
		{0x2645100, ""}, // past the last function
	}
	for _, c := range cases {
		fn, ok := x.Lookup(c.pc)
		if got := fn.Name; ok != (c.want != "") || got != c.want {
			t.Errorf("Lookup(%#x) = %q, %v; want %q", c.pc, got, ok, c.want)
		}
	}
}

func TestWriteRefusesInvalid(t *testing.T) {
	x := sampleIndex()
	x.Funcs[1].Name = "bad\nname"
	if err := x.Write(&bytes.Buffer{}); err == nil {
		t.Fatal("Write accepted a name with a newline")
	}
}
