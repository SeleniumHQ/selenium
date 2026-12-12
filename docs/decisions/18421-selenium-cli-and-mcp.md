# 18421. Selenium CLI and MCP server scope and releases

- Status: Proposed
- Discussion: https://github.com/SeleniumHQ/selenium/pull/18421

## Context

Selenium now has two user-facing tools that are not language bindings:

- **The CLI**: the Selenium Manager binary (Rust, `rust/`), which besides resolving drivers and
  browsers now downloads Grid and writes agent guidance into a project (`--init-skills`,
  `--init-rules`). It is published on its own as `@selenium/manager` on npm and
  `selenium-manager` on PyPI.
- **The MCP server**: `@selenium/mcp` (`SeleniumHQ/mcp`, Node), which exposes a browser driven
  through the JavaScript binding to coding agents as Model Context Protocol tools.

Neither changes the WebDriver API or any binding, but both are things users install and build
on, so the project needs to say what they are and when they can ship. Record 17741 already
settles Selenium Manager's independent versioning and its command-line contract; this record
does not reopen it.

## Decisions

1. **Neither tool waits for Selenium 5.** The CLI and the MCP server are released when they
   are ready, on their own schedules, and are not part of the Selenium 5 charter.
2. **The CLI is the Selenium Manager binary.** Selenium ships one official command-line binary.
   New CLI features are added to it rather than to a second binary, and they are bound by the
   contract in 17741. It keeps the name Selenium Manager.
3. **The MCP server is a separate package built on the JavaScript binding.** It is not part of
   the CLI binary and does not reimplement WebDriver; it drives the browser through
   `selenium-webdriver` and gets drivers through Selenium Manager like any binding user.
4. **The MCP server is versioned independently of the bindings, starting below 1.0.** Before
   1.0 its tools, their arguments and its command-line flags may change between releases. From
   1.0 they follow the project's deprecation policy.

## Considered options

- **Release timing (1).**
  - Ship with Selenium 5. Rejected: neither tool changes the bindings, and tying them to the
    charter adds scope to a release that is meant to stay small.
  - Ship when ready, independently — **selected**.
- **Where CLI features live (2).**
  - A new `selenium` binary alongside Selenium Manager. Rejected: two Rust binaries with
    overlapping download, cache and configuration code, and two contracts to keep compatible.
  - Extend the binary under a new name, such as Selenium CLI. Rejected: users and every
    binding already invoke `selenium-manager`, and it is already published under that name, so
    a rename means a second name to support and a deprecation cycle for no change in behavior.
  - Extend the Selenium Manager binary and keep its name — **selected**.
- **Where the MCP server lives (3).**
  - Inside the CLI binary. Rejected: it would need its own WebDriver client in Rust, separate
    from every binding, and agents would get behavior no binding user sees.
  - A package built on a binding — **selected**. JavaScript, because MCP clients start servers
    with `npx` and the reference MCP SDK is in TypeScript.
- **MCP versioning (4).**
  - Take the bindings' version. Rejected: it forces empty releases and ties tool changes to the
    bindings' release train.
  - Start at 1.0 with the deprecation policy from day one. Rejected: the MCP tool surface is
    still tracking a young protocol and how agents use it, so it needs room to change first.
  - Independent version starting below 1.0 — **selected**.

## Consequences

- The CLI and MCP server can be announced and released now, without a TLC vote per release.
- Every CLI feature added to the Selenium Manager binary becomes part of the 17741 contract,
  which raises the bar for adding one.
- The MCP server can only offer what the JavaScript binding supports; a gap there is fixed in
  the binding, which then benefits every JavaScript user.
- Users can build on MCP tool names now, but must expect breaking changes until 1.0.
