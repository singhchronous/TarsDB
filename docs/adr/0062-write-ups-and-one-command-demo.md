# 0062. Milestone 10: a one-command demo checked in CI, and where the write-ups live

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 17.1, 17.4, 16.6, 16.7

## Context

Milestone 10's "done when" (design 17.1) is that a reader can clone the repository, run one command, and see a
simulation pass and a planted bug caught. The design names the write-ups (README with an architecture diagram,
bug write-ups, two postmortems, a runbook, a blog post) but not the command, which planted bug it shows, or
where a blog post lives; its repository layout (17.4) has no place for one.

## Decision

- **`./demo.sh`** at the repository's root: finds JDK 25, builds only the simulator and what it needs (tests
  skipped; `mvn verify` runs them), runs seeds 1 to 300 with no bug and requires every one to pass, runs the
  same seeds with planted bug B6, and replays the first seed that catches it, printing the operations no order
  can explain. B6 (reads answered by a leader that never checks it still leads) and not B1: B1 is caught by
  an invariant check in every seed within a second, which shows little; B6 is caught by the end-to-end
  linearizability check in a few seeds out of hundreds, which is the kind of bug the simulator exists to find.
  Seeds run independently, so the result is the same on every machine.
- **CI runs `./demo.sh`** after `mvn verify`, so the README's first command cannot break unnoticed.
- **The architecture diagram is Mermaid** in the README: GitHub renders it, and as text it changes with the code.
- **Where things live:** `docs/postmortems/` (three, not two: a simulator-found consensus bug, a performance
  collapse, and an operational incident), `docs/runbook.md` (design 16.6's six situations, with the real metric
  names), `docs/blog/` (two posts, simulation and the write tail, to be republished elsewhere), and an index
  in `docs/bugs/README.md`.
- **The runbook states the limit plainly**: a node that lost its disk is lost (design 3.5), and without
  membership changes (17.3) full redundancy comes back only as a new cluster.

## Consequences

- One command answers "does it work?" in about a minute from a fresh clone, on any machine with JDK 25 and
  Maven, and CI keeps it working.
- The write-ups cite the decision records, bug write-ups and results they summarise, so each claim can be
  traced to its evidence.
