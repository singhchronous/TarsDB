// Command porcupine-check checks the simulator's client histories with Porcupine, an independent
// linearizability checker, and fails if its verdict on any history differs from ours (design 13.2, 14.4;
// ADR 0014, ADR 0054).
//
//	java -jar tars-sim/target/tars-sim.jar export --seeds 1..200 --out histories
//	go run ./tools/porcupine-check histories
//
// The files are written by io.tarsdb.check.HistoryJson. A history our checker could not decide ("unknown")
// is skipped, and so is one Porcupine cannot decide within its time limit; both are counted.
package main

import (
	"encoding/json"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"sort"
	"time"

	"github.com/anishathalye/porcupine"
)

type history struct {
	Seed       int64       `json:"seed"`
	Verdict    string      `json:"verdict"`
	Operations []operation `json:"operations"`
}

// operation is one client call. Keys and values are hex; nil means absent.
type operation struct {
	Client   int     `json:"client"`
	Key      string  `json:"key"`
	Op       string  `json:"op"` // put, delete, cas, get
	Expected *string `json:"expected"`
	Value    *string `json:"value"`
	Invoke   int64   `json:"invoke"`
	Complete *int64  `json:"complete"` // nil: the outcome is unknown
	Outcome  string  `json:"outcome"`  // ok, cas-failed, read, unknown
	Observed *string `json:"observed"`
}

// state is one key's value; the model is checked key by key, as ours is.
type state struct {
	present bool
	value   string
}

func of(v *string) state {
	if v == nil {
		return state{}
	}
	return state{present: true, value: *v}
}

// step is the register model: put, delete, compare-and-set and get on one key. A write whose outcome is
// unknown may be placed anywhere after its invocation, including after everything else, where it changes
// nothing anyone saw: so "may or may not have happened" needs no special case here.
func step(s, in, out interface{}) (bool, interface{}) {
	current := s.(state)
	op := in.(operation)
	outcome := out.(operation)
	switch op.Op {
	case "put":
		return outcome.Outcome != "cas-failed", of(op.Value)
	case "delete":
		return outcome.Outcome != "cas-failed", state{}
	case "cas":
		matches := current == of(op.Expected)
		switch outcome.Outcome {
		case "unknown":
			if matches {
				return true, of(op.Value)
			}
			return true, current
		case "ok":
			return matches, of(op.Value)
		case "cas-failed":
			return !matches && current == of(outcome.Observed), current
		}
	case "get":
		return outcome.Outcome == "read" && current == of(outcome.Observed), current
	}
	return false, current
}

var model = porcupine.Model{
	Partition: func(ops []porcupine.Operation) [][]porcupine.Operation {
		byKey := map[string][]porcupine.Operation{}
		var keys []string
		for _, op := range ops {
			k := op.Input.(operation).Key
			if _, seen := byKey[k]; !seen {
				keys = append(keys, k)
			}
			byKey[k] = append(byKey[k], op)
		}
		sort.Strings(keys)
		parts := make([][]porcupine.Operation, 0, len(keys))
		for _, k := range keys {
			parts = append(parts, byKey[k])
		}
		return parts
	},
	Init:  func() interface{} { return state{} },
	Step:  step,
	Equal: func(a, b interface{}) bool { return a.(state) == b.(state) },
}

func check(h history, limit time.Duration) porcupine.CheckResult {
	ops := make([]porcupine.Operation, 0, len(h.Operations))
	for _, op := range h.Operations {
		ret := int64(math.MaxInt64)
		if op.Complete != nil {
			ret = *op.Complete
		}
		ops = append(ops, porcupine.Operation{ClientId: op.Client, Input: op, Call: op.Invoke, Output: op, Return: ret})
	}
	return porcupine.CheckOperationsTimeout(model, ops, limit)
}

func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: porcupine-check DIR")
		os.Exit(2)
	}
	files, err := filepath.Glob(filepath.Join(os.Args[1], "*.json"))
	if err != nil || len(files) == 0 {
		fmt.Fprintln(os.Stderr, "no histories in", os.Args[1])
		os.Exit(2)
	}
	sort.Strings(files)
	agreed, skipped, disagreed := 0, 0, 0
	for _, file := range files {
		data, err := os.ReadFile(file)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(2)
		}
		var h history
		if err := json.Unmarshal(data, &h); err != nil {
			fmt.Fprintln(os.Stderr, file+":", err)
			os.Exit(2)
		}
		if h.Verdict == "unknown" {
			skipped++
			continue
		}
		var theirs string
		switch check(h, time.Minute) {
		case porcupine.Ok:
			theirs = "linearizable"
		case porcupine.Illegal:
			theirs = "not-linearizable"
		default:
			skipped++
			fmt.Printf("seed %d: Porcupine ran out of time\n", h.Seed)
			continue
		}
		if theirs == h.Verdict {
			agreed++
		} else {
			disagreed++
			fmt.Printf("seed %d: ours says %s, Porcupine says %s\n", h.Seed, h.Verdict, theirs)
		}
	}
	fmt.Printf("%d histories: %d agree, %d disagree, %d undecided\n", len(files), agreed, disagreed, skipped)
	if disagreed > 0 {
		os.Exit(1)
	}
}
