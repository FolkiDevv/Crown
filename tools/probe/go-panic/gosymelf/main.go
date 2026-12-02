// Throwaway research tool for FolkiDevv/Crown#76: symbolizes rel_pc values (debuggerd's "pc" column, relative to the
// ELF load bias) in a stripped (-s -w) Go c-shared library such as libthrone.so, from .gopclntab alone.
//
//	go run . <libthrone.so> <rel_pc hex>...
//
// `go tool addr2line` takes the .text section start as the base of pclntab's function offsets. In an externally linked
// c-shared library .text starts with C code, so the Go text (runtime.text) begins later and every lookup is shifted.
// The real base is runtime.moduledata.text: Go 1.27 no longer fills pcHeader.textStart, and in a shared object
// moduledata's pointers are R_X86_64_RELATIVE relocations, so this tool reads their addends.
package main

import (
	"debug/elf"
	"debug/gosym"
	"fmt"
	"os"
	"strconv"
)

func main() {
	f, err := elf.Open(os.Args[1])
	check(err)
	pcln := f.Section(".gopclntab")
	if pcln == nil {
		fail("no .gopclntab")
	}
	data, err := pcln.Data()
	check(err)
	ptr := uint64(data[7])
	// Go 1.27 no longer fills pcHeader.textStart; the base is runtime.moduledata.text. moduledata starts with a
	// pointer to the pcHeader (a RELATIVE relocation whose addend is the .gopclntab address), and text is its 23rd
	// word: pcHeader, 6 slices (3 words each), findfunctab, minpc, maxpc, text.
	if ptr != 8 {
		fail("only 64-bit RELA objects are handled")
	}
	moduledata := relocatedAt(f, func(off, addend uint64) bool { return addend == pcln.Addr })
	textStart := relativeAddend(f, moduledata+22*ptr)
	text := f.Section(".text")
	fmt.Printf("build-id %s; .text %#x; moduledata.text %#x (delta %#x)\n", buildID(f), text.Addr, textStart, textStart-text.Addr)
	table, err := gosym.NewTable(nil, gosym.NewLineTable(data, textStart))
	check(err)
	for _, arg := range os.Args[2:] {
		pc, err := strconv.ParseUint(arg, 0, 64)
		check(err)
		file, line, fn := table.PCToLine(pc)
		name := "??"
		if fn != nil {
			name = fn.Name
		}
		fmt.Printf("%#x %s %s:%d\n", pc, name, file, line)
	}
}

// relocatedAt returns r_offset of the first Elf64_Rela entry that match accepts.
func relocatedAt(f *elf.File, match func(off, addend uint64) bool) uint64 {
	for _, s := range f.Sections {
		if s.Type != elf.SHT_RELA {
			continue
		}
		d, err := s.Data()
		check(err)
		for i := 0; i+24 <= len(d); i += 24 {
			off, addend := f.ByteOrder.Uint64(d[i:]), f.ByteOrder.Uint64(d[i+16:])
			if match(off, addend) {
				return off
			}
		}
	}
	fail("no matching relocation")
	return 0
}

func relativeAddend(f *elf.File, at uint64) uint64 {
	var found uint64
	relocatedAt(f, func(off, addend uint64) bool {
		if off == at {
			found = addend
			return true
		}
		return false
	})
	return found
}

func buildID(f *elf.File) string {
	s := f.Section(".note.gnu.build-id")
	if s == nil {
		return "none"
	}
	d, err := s.Data()
	check(err)
	return fmt.Sprintf("%x", d[16:]) // namesz 4, descsz 4, type 4, "GNU\0"
}

func check(err error) {
	if err != nil {
		fail(err.Error())
	}
}

func fail(msg string) {
	fmt.Fprintln(os.Stderr, msg)
	os.Exit(1)
}
