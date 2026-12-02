package main

import (
	"debug/elf"
	"debug/gosym"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"sort"
)

// abiByMachine maps the ELF machine to the Android ABI name used in the APK (lib/<abi>/) and in tombstones.
var abiByMachine = map[elf.Machine]string{
	elf.EM_AARCH64: "arm64-v8a",
	elf.EM_ARM:     "armeabi-v7a",
	elf.EM_X86_64:  "x86_64",
	elf.EM_386:     "x86",
}

// relativeTypes are the R_*_RELATIVE relocation types: the word at r_offset becomes load bias + addend.
var relativeTypes = map[elf.Machine]uint32{
	elf.EM_AARCH64: uint32(elf.R_AARCH64_RELATIVE),
	elf.EM_ARM:     uint32(elf.R_ARM_RELATIVE),
	elf.EM_X86_64:  uint32(elf.R_X86_64_RELATIVE),
	elf.EM_386:     uint32(elf.R_386_RELATIVE),
}

// moduledata word offsets (Go 1.27 runtime/symtab.go, written by cmd/link/internal/ld/symtab.go): pcHeader, six
// slices of three words, findfunctab, then minpc, maxpc, text, etext.
const (
	mdMinPC = 1 + 6*3 + 1
	mdMaxPC = mdMinPC + 1
	mdText  = mdMinPC + 2
	mdEText = mdMinPC + 3
)

// Build reads a stripped Go c-shared library (libthrone.so) and returns its function index.
//
// `go tool addr2line` takes the .text section start as the base of the pclntab function offsets. In an externally
// linked c-shared library .text starts with C code, so Go's runtime.text begins later (0x80 on x86_64) and every lookup
// is shifted; Go 1.27 no longer writes textStart into the pclntab header either. The real base is
// runtime.moduledata.text. moduledata's first word points to the pclntab header (the start of .gopclntab); in a shared
// object its words are RELATIVE relocations, whose addend is in the RELA entry (arm64, x86_64) or in place (REL on
// armv7, RELR).
func Build(f *elf.File) (*Index, error) {
	abi, ok := abiByMachine[f.Machine]
	if !ok {
		return nil, fmt.Errorf("unsupported ELF machine %v", f.Machine)
	}
	buildID, err := gnuBuildID(f)
	if err != nil {
		return nil, err
	}
	pcln := f.Section(".gopclntab")
	if pcln == nil {
		return nil, fmt.Errorf("no .gopclntab section: not a Go library")
	}
	data, err := pcln.Data()
	if err != nil {
		return nil, fmt.Errorf(".gopclntab: %w", err)
	}
	text, err := moduledataText(f, pcln.Addr)
	if err != nil {
		return nil, err
	}
	table, err := gosym.NewTable(nil, gosym.NewLineTable(data, text))
	if err != nil {
		return nil, fmt.Errorf("pclntab: %w", err)
	}
	x := &Index{BuildID: buildID, ABI: abi, Text: text}
	for _, fn := range table.Funcs {
		x.Funcs = append(x.Funcs, Func{Start: fn.Entry, End: fn.End, Name: fn.Name})
	}
	sort.Slice(x.Funcs, func(i, j int) bool { return x.Funcs[i].Start < x.Funcs[j].Start })
	if len(x.Funcs) == 0 || x.Funcs[0].Start < text {
		return nil, fmt.Errorf("pclntab functions do not start at runtime.text %#x", text)
	}
	return x, x.validate()
}

// gnuBuildID returns the NT_GNU_BUILD_ID note as hex.
func gnuBuildID(f *elf.File) (string, error) {
	s := f.Section(".note.gnu.build-id")
	if s == nil {
		return "", fmt.Errorf("no .note.gnu.build-id section")
	}
	d, err := s.Data()
	if err != nil {
		return "", err
	}
	return parseBuildIDNote(d, f.ByteOrder)
}

// parseBuildIDNote reads one ELF note: namesz, descsz, type (4 bytes each), the name padded to 4, the descriptor.
func parseBuildIDNote(d []byte, bo binary.ByteOrder) (string, error) {
	for len(d) >= 12 {
		namesz, descsz, typ := bo.Uint32(d), bo.Uint32(d[4:]), bo.Uint32(d[8:])
		nameEnd := 12 + align4(uint64(namesz))
		if nameEnd+uint64(descsz) > uint64(len(d)) {
			break
		}
		if typ == ntGNUBuildID && namesz == 4 && string(d[12:16]) == "GNU\x00" && descsz > 0 {
			return hex.EncodeToString(d[nameEnd : nameEnd+uint64(descsz)]), nil
		}
		d = d[min(nameEnd+align4(uint64(descsz)), uint64(len(d))):]
	}
	return "", fmt.Errorf("no GNU build-id note")
}

// ntGNUBuildID is NT_GNU_BUILD_ID (elf.h); debug/elf has no constant for it.
const ntGNUBuildID = 3

func align4(n uint64) uint64 { return (n + 3) &^ 3 }

// image is the relocated view of the library's data: a word is the RELATIVE addend for its address when the RELA
// tables have one, else the bytes stored in the file (REL and RELR keep the addend in place).
type image struct {
	f      *elf.File
	ptr    uint64
	addend map[uint64]uint64
}

func newImage(f *elf.File) (*image, error) {
	img := &image{f: f, ptr: 8, addend: map[uint64]uint64{}}
	if f.Class == elf.ELFCLASS32 {
		img.ptr = 4
	}
	relative := relativeTypes[f.Machine]
	for _, s := range f.Sections {
		if s.Type != elf.SHT_RELA {
			continue
		}
		d, err := s.Data()
		if err != nil {
			return nil, fmt.Errorf("%s: %w", s.Name, err)
		}
		readRela(d, f.Class, f.ByteOrder, relative, img.addend)
	}
	return img, nil
}

// readRela adds the RELATIVE entries of one SHT_RELA section to out (r_offset -> r_addend).
func readRela(d []byte, class elf.Class, bo binary.ByteOrder, relative uint32, out map[uint64]uint64) {
	if class == elf.ELFCLASS64 {
		for i := 0; i+24 <= len(d); i += 24 {
			if uint32(elf.R_TYPE64(bo.Uint64(d[i+8:]))) == relative {
				out[bo.Uint64(d[i:])] = bo.Uint64(d[i+16:])
			}
		}
		return
	}
	for i := 0; i+12 <= len(d); i += 12 {
		if elf.R_TYPE32(bo.Uint32(d[i+4:])) == relative {
			out[uint64(bo.Uint32(d[i:]))] = uint64(bo.Uint32(d[i+8:]))
		}
	}
}

// word returns the pointer-sized value at virtual address addr after RELATIVE relocation with a zero load bias.
func (img *image) word(addr uint64) (uint64, bool) {
	if v, ok := img.addend[addr]; ok {
		return v, true
	}
	for _, s := range img.f.Sections {
		if s.Type != elf.SHT_PROGBITS || s.Flags&elf.SHF_ALLOC == 0 || addr < s.Addr || addr+img.ptr > s.Addr+s.Size {
			continue
		}
		b := make([]byte, img.ptr)
		if _, err := s.ReadAt(b, int64(addr-s.Addr)); err != nil {
			return 0, false
		}
		return img.decode(b), true
	}
	return 0, false
}

func (img *image) decode(b []byte) uint64 {
	if img.ptr == 4 {
		return uint64(img.f.ByteOrder.Uint32(b))
	}
	return img.f.ByteOrder.Uint64(b)
}

// moduledataText finds runtime.firstmoduledata by its first word (the pclntab header address) and returns its text
// field. Every candidate must look like moduledata: .text start <= text <= minpc < maxpc <= etext <= .text end.
func moduledataText(f *elf.File, pcHeader uint64) (uint64, error) {
	img, err := newImage(f)
	if err != nil {
		return 0, err
	}
	textSec := f.Section(".text")
	if textSec == nil {
		return 0, fmt.Errorf("no .text section")
	}
	candidates := map[uint64]bool{}
	for off, v := range img.addend {
		if v == pcHeader {
			candidates[off] = true
		}
	}
	for _, s := range f.Sections {
		if s.Type != elf.SHT_PROGBITS || s.Flags&elf.SHF_ALLOC == 0 || s.Flags&elf.SHF_WRITE == 0 {
			continue
		}
		d, err := s.Data()
		if err != nil {
			return 0, fmt.Errorf("%s: %w", s.Name, err)
		}
		// moduledata is pointer-aligned: start at the section's first aligned address
		for i := (img.ptr - s.Addr%img.ptr) % img.ptr; i+img.ptr <= uint64(len(d)); i += img.ptr {
			if img.decode(d[i:i+img.ptr]) == pcHeader {
				candidates[s.Addr+i] = true
			}
		}
	}
	found := map[uint64]bool{}
	for md := range candidates {
		if text, ok := checkModuledata(img, md, textSec.Addr, textSec.Addr+textSec.Size); ok {
			found[text] = true
		}
	}
	switch len(found) {
	case 0:
		return 0, fmt.Errorf("runtime.moduledata not found (%d words point to .gopclntab)", len(candidates))
	case 1:
		for text := range found {
			return text, nil
		}
	}
	return 0, fmt.Errorf("%d different runtime.moduledata text values", len(found))
}

func checkModuledata(img *image, md, textLo, textHi uint64) (uint64, bool) {
	var v [4]uint64
	for i, w := range []uint64{mdMinPC, mdMaxPC, mdText, mdEText} {
		x, ok := img.word(md + w*img.ptr)
		if !ok {
			return 0, false
		}
		v[i] = x
	}
	minpc, maxpc, text, etext := v[0], v[1], v[2], v[3]
	if textLo <= text && text <= minpc && minpc < maxpc && maxpc <= etext && etext <= textHi {
		return text, true
	}
	return 0, false
}
