// Command gosymindex writes the function index of a stripped Go c-shared library (Crown's libthrone.so, one ABI) for
// the telemetry backend, which names the libthrone.so frames of native crashes by it (openspec change
// add-proactive-telemetry, design.md D12).
//
//	gosymindex [-abi <abi>] [-o <file>] <libthrone.so>   write the index (stdout without -o)
//	gosymindex -build-id [-abi <abi>] <libthrone.so>     print only the GNU build-id (no pclntab needed)
//	gosymindex -lookup <index> <pc hex>...               name the functions of addresses from an index
//
// The format is described at Index.Write. It needs only .gopclntab and the GNU build-id note, both present in the
// stripped library that ships in the APK.
package main

import (
	"debug/elf"
	"flag"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
)

func main() {
	if err := run(os.Args[1:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, "gosymindex:", err)
		os.Exit(1)
	}
}

func run(args []string, stdout io.Writer) error {
	fs := flag.NewFlagSet("gosymindex", flag.ContinueOnError)
	abi := fs.String("abi", "", "fail unless the library is built for this Android ABI")
	out := fs.String("o", "", "write the index to this file instead of stdout")
	lookup := fs.String("lookup", "", "read this index and print the function of each address argument")
	onlyID := fs.Bool("build-id", false, "print only the GNU build-id of the library")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *lookup != "" {
		return runLookup(*lookup, fs.Args(), stdout)
	}
	if fs.NArg() != 1 {
		return fmt.Errorf("usage: gosymindex [-abi <abi>] [-o <file>] <libthrone.so>")
	}
	f, err := elf.Open(fs.Arg(0))
	if err != nil {
		return err
	}
	defer f.Close()
	if *onlyID {
		if a := abiByMachine[f.Machine]; *abi != "" && a != *abi {
			return fmt.Errorf("%s is built for %q, not %s", fs.Arg(0), a, *abi)
		}
		id, err := gnuBuildID(f)
		if err != nil {
			return err
		}
		if !buildIDPattern.MatchString(id) {
			return fmt.Errorf("bad build-id %q", id)
		}
		_, err = fmt.Fprintln(stdout, id)
		return err
	}
	x, err := Build(f)
	if err != nil {
		return err
	}
	if *abi != "" && x.ABI != *abi {
		return fmt.Errorf("%s is built for %s, not %s", fs.Arg(0), x.ABI, *abi)
	}
	if *out == "" {
		return x.Write(stdout)
	}
	w, err := os.Create(*out)
	if err != nil {
		return err
	}
	if err := x.Write(w); err != nil {
		w.Close()
		return err
	}
	return w.Close()
}

func runLookup(path string, pcs []string, stdout io.Writer) error {
	r, err := os.Open(path)
	if err != nil {
		return err
	}
	defer r.Close()
	x, err := Parse(r)
	if err != nil {
		return err
	}
	for _, s := range pcs {
		pc, err := strconv.ParseUint(strings.TrimPrefix(strings.ToLower(s), "0x"), 16, 64)
		if err != nil {
			return fmt.Errorf("bad address %q", s)
		}
		if fn, ok := x.Lookup(pc); ok {
			_, err = fmt.Fprintf(stdout, "%x %s+%#x\n", pc, fn.Name, pc-fn.Start)
		} else {
			_, err = fmt.Fprintf(stdout, "%x ??\n", pc)
		}
		if err != nil {
			return err
		}
	}
	return nil
}
