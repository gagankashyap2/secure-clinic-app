# ADR 0003: Trunk-based Git workflow

Status: Proposed

## Context
One developer, strict quality gates, and releases that must be easy to roll back.

## Decision
- `main` is the only long-lived branch and is always releasable
- Short-lived branches, small pull requests, squash merge, Conventional Commits
- Required status checks and a pull request for every change; no force-push
- Releases are semantic version tags on `main`, published as immutable images

## Consequences
- Problems surface early, and each change is easy to revert
- Unfinished features must be unreachable or complete within a slice
- A solo author cannot approve their own pull request, so required approvals stay at 0; a separate read-only review pass replaces it

## Rejected
- Git Flow: extra long-lived branches with no benefit at this size
