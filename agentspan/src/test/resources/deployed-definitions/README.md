# Deployed agent definitions

A deployed agent keeps the workflow definition that the server compiled at deploy time. It runs that stored definition until it is deployed again. The INLINE scripts in the definition (state merge, context injection, swarm handoff) come from the old compiler. The task mappers and system tasks come from the running server.

Each folder holds definitions compiled by the server at one `main` commit, named after that commit. Two tests run them on the current server code, so a change that breaks a deployed agent fails a test:

- `DeployedDefinitionCompatibilityTest` (agentspan unit test) runs the stored INLINE scripts and the task mapper, with no LLM calls.
- `DeployedAgentCompatibilityTests` (e2e) stores each definition on a running server, starts the agent by name, and runs it with real LLM calls. Each test runs only when its provider's API key is set.

| Folder | Compiled by |
|---|---|
| `517f9aaa4` | `main` before `_last_tool_results` held metadata only |

## Adding a folder

Add a folder when a compiler change alters what a stored definition expects from the server, or how its scripts work together.

1. Check out the `main` commit before the change.
2. Compile the agents with `new AgentCompiler().compile(config)` and write each `WorkflowDef` as JSON (for example from a temporary test).
3. Save the files here in a folder named after the commit, and add a row to the table.
4. Add test cases for the new folder to both tests.
