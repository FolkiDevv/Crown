# Issue tracker: GitHub

Issues and specs for this repo live as GitHub issues in **`FolkiDevv/Crown`**. Use the `gh` CLI for all operations.

This repo is a fork of `throneproj/ThroneForAndroid` (remote `upstream`). Plain `gh` run inside the clone resolves to the **upstream parent**, so always pass `-R FolkiDevv/Crown` (or `--repo`) on every command below. Never file issues, comments or labels into `throneproj/ThroneForAndroid`.

## Conventions

- **Create an issue**: `gh issue create -R FolkiDevv/Crown --title "..." --body "..."`. Use a heredoc for multi-line bodies.
- **Read an issue**: `gh issue view <number> -R FolkiDevv/Crown --json number,title,body,labels,comments`.
- **List issues**: `gh issue list -R FolkiDevv/Crown --state open --json number,title,body,labels,comments --jq '[.[] | {number, title, body, labels: [.labels[].name], comments: [.comments[].body]}]'` with appropriate `--label` and `--state` filters.
- **Make an issue a sub-issue of a parent**: `gh issue create -R FolkiDevv/Crown --parent <parent> ...`, or `gh issue edit <parent> -R FolkiDevv/Crown --add-sub-issue <child>` afterwards (`gh` 2.94+). Older `gh`: `gh api --method POST repos/FolkiDevv/Crown/issues/<parent>/sub_issues -F sub_issue_id=<child-db-id>` (database id, as in **Blocking** below). Without sub-issues, put `Part of #<parent>` at the top of the child body.
- **Blocking**: GitHub's **native issue dependencies**, the canonical, UI-visible representation. Add an edge with `gh issue create -R FolkiDevv/Crown --blocked-by <n>,<n> ...` or `gh issue edit <child> -R FolkiDevv/Crown --add-blocked-by <blocker>` (`gh` 2.94+). Older `gh`: `gh api --method POST repos/FolkiDevv/Crown/issues/<child>/dependencies/blocked_by -F issue_id=<blocker-db-id>`, where `<blocker-db-id>` is the blocker's numeric **database id** (`gh api repos/FolkiDevv/Crown/issues/<n> --jq .id`, _not_ the `#number` or `node_id`). Where dependencies aren't available, fall back to a `Blocked by: #<n>, #<n>` line at the top of the child body. A ticket is unblocked when every blocker is closed.
- **Count open blockers**: `gh api repos/FolkiDevv/Crown/issues/<n> --jq .issue_dependencies_summary.blocked_by` (open blockers only; 0 means startable). `gh issue view <n> -R FolkiDevv/Crown --json blockedBy` also lists closed blockers, so filter it: `--jq '[.blockedBy.nodes[] | select(.state == "OPEN")] | length'`.
- **Comment on an issue**: `gh issue comment <number> -R FolkiDevv/Crown --body "..."`
- **Apply / remove labels**: `gh issue edit <number> -R FolkiDevv/Crown --add-label "..."` / `--remove-label "..."`
- **Close**: post the explanation with `gh issue comment <number> -R FolkiDevv/Crown --body "..."`, then `gh issue close <number> -R FolkiDevv/Crown`. On an already-closed issue, `gh issue close --comment` drops the comment and still exits 0.

## Pull requests as a triage surface

**PRs as a request surface: no.** _(Set to `yes` if this repo treats external PRs as feature requests; `/triage` reads this flag.)_

When set to `yes`, PRs run through the same labels and states as issues, using the `gh pr` equivalents (still with `-R FolkiDevv/Crown`):

- **Read a PR**: `gh pr view <number> -R FolkiDevv/Crown`, then `gh pr view <number> -R FolkiDevv/Crown --comments` (off a TTY, `--comments` prints only the comments, not the body), and `gh pr diff <number> -R FolkiDevv/Crown` for the diff.
- **List external PRs for triage**: `gh api --paginate 'repos/FolkiDevv/Crown/pulls?state=open' --jq '.[] | select(.author_association | IN("OWNER","MEMBER","COLLABORATOR") | not) | {number, title, author: .user.login, author_association, labels: [.labels[].name]}'`.
- **Comment / label / close**: `gh pr comment`, `gh pr edit --add-label`/`--remove-label`, `gh pr close` (each with `-R FolkiDevv/Crown`).

GitHub shares one number space across issues and PRs, so a bare `#42` may be either: resolve with `gh pr view 42 -R FolkiDevv/Crown` and fall back to `gh issue view 42 -R FolkiDevv/Crown`.

## When a skill says "publish to the issue tracker"

Create a GitHub issue in `FolkiDevv/Crown`.

## When a skill says "fetch the relevant ticket"

Read it as in **Read an issue** above.

## Wayfinding operations

Used by `/wayfinder`. The **map** is a single issue with **child** issues as tickets.

- **Map**: a single issue labelled `wayfinder:map`, holding the Notes / Decisions-so-far / Fog body. `gh issue create -R FolkiDevv/Crown --label wayfinder:map`.
- **Child ticket**: an issue linked to the map as a GitHub sub-issue (see **Make an issue a sub-issue of a parent**). Where sub-issues aren't enabled, add the child to a task list in the map body and put `Part of #<map>` at the top of the child body. Labels: `wayfinder:<type>` (`research`/`prototype`/`grilling`/`task`). Once claimed, the ticket is assigned to the driving dev.
- **Blocking**: see **Blocking** under Conventions.
- **Frontier query**: list the map's open sub-issues with no assignee and no open blocker, in map order; the first wins. `gh api --paginate repos/FolkiDevv/Crown/issues/<map>/sub_issues --jq '.[] | select(.state == "open" and (.assignees | length) == 0 and .issue_dependencies_summary.blocked_by == 0) | "#\(.number) \(.title)"'`. Without sub-issues, read the children from the map's task list instead, and drop any with an assignee or an open issue in its `Blocked by` line.
- **Claim**: `gh issue edit <n> -R FolkiDevv/Crown --add-assignee @me`, the session's first write.
- **Resolve**: `gh issue comment <n> -R FolkiDevv/Crown --body "<answer>"`, then `gh issue close <n> -R FolkiDevv/Crown`, then append a context pointer (gist + link) to the map's Decisions-so-far.
