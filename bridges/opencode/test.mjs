// Runs the OpenCode bridge against a fake OpenCode host: node bridges/opencode/test.mjs
// (Node 22.18+ or 23.6+, which run TypeScript directly).
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import { fileURLToPath, pathToFileURL } from "node:url"

const work = fs.mkdtempSync(path.join(os.tmpdir(), "orbs-opencode-"))
const home = path.join(work, "home")
fs.mkdirSync(path.join(home, "inbox"), { recursive: true })
const fake = path.join(work, "node_modules", "@opencode", "plugin")
fs.mkdirSync(fake, { recursive: true })
fs.writeFileSync(path.join(fake, "package.json"), JSON.stringify({ name: "@opencode/plugin", type: "module", exports: "./index.js" }))
fs.writeFileSync(path.join(fake, "index.js"), "export const Plugin = { define: (p) => p }\n")
fs.writeFileSync(path.join(work, "package.json"), JSON.stringify({ type: "module" }))
fs.copyFileSync(path.join(path.dirname(fileURLToPath(import.meta.url)), "agent-orbs.ts"), path.join(work, "agent-orbs.ts"))
process.env.AGENT_ORBS_HOME = home
fs.writeFileSync(path.join(home, "instructions.json"), JSON.stringify({ profiles: { butler: "ORB INSTRUCTIONS (butler)" } }))
fs.writeFileSync(path.join(home, "app-alive"), String(Date.now()))
const { default: plugin } = await import(pathToFileURL(path.join(work, "agent-orbs.ts")).href)
const hooks = {}, tools = [], prompts = []
let push
const queue = []
const ctx = {
  location: { directory: "/work/demo" },
  session: {
    hook: async (name, cb) => { hooks[name] = cb; return { dispose: async () => {} } },
    get: async ({ sessionID }) => ({ id: sessionID, title: "Fix the flaky test", location: { directory: "/work/demo" } }),
    context: async () => [{ type: "user", text: "hi" }, { type: "assistant", content: [{ type: "text", text: "All green." }, { type: "tool", name: "x" }, { type: "text", text: "Two files changed." }] }],
    prompt: async (input) => { prompts.push(input); return { id: "m9" } },
  },
  tool: { transform: async (cb) => { cb({ add: (t) => tools.push(t) }); return { dispose: async () => {} } } },
  event: { subscribe: () => ({ [Symbol.asyncIterator]: () => ({ next: () => new Promise(r => queue.length ? r({ value: queue.shift(), done: false }) : (push = (v) => r({ value: v, done: false }))) }) }) },
}
const emit = (e) => push ? (push(e), push = undefined) : queue.push(e)
const tick = (ms = 30) => new Promise(r => setTimeout(r, ms))
const cleanup = await plugin.setup(ctx)
const read = (sid) => JSON.parse(fs.readFileSync(path.join(home, "sessions", sid + ".json"), "utf8"))
const check = (ok, what) => { console.log((ok ? "ok   " : "FAIL ") + what); if (!ok) process.exitCode = 1 }

// a session without an orb: no tool, no instructions
const other = { sessionID: "ses_other", system: [], tools: { orb_say: {}, read: {} } }
await hooks.context(other)
check(!("orb_say" in other.tools) && other.system.length === 0, "other sessions don't see the orb")

await hooks.prompt({ sessionID: "ses_1", messageID: "msg_1", prompt: { text: "$orb Demo" } })
check(fs.existsSync(path.join(home, "joined", "ses_1.json")), "$orb joins")
let s = read("ses_1")
check(s.title === "Demo" && s.dictation === "inbox" && s.agent === "opencode" && s.working && s.pid === process.pid, "session file written")
const call = { sessionID: "ses_1", system: [], tools: { orb_say: {} } }
await hooks.context(call)
check(call.system[0].text.startsWith("ORB INSTRUCTIONS") && call.system[0].text.includes("Acknowledge"), "instructions and greeting added")
check("orb_say" in call.tools, "joined session keeps the tool")
const out = await tools[0].execute({ text: "Done, sir.", title: "Flaky test" }, { sessionID: "ses_1" })
check(out.content.startsWith("Handed"), "orb_say hands it over")
emit({ type: "permission.asked", data: { sessionID: "ses_1", action: "bash", resources: ["git push origin main"] } }); await tick()
check(read("ses_1").waiting?.detail === "run git", "permission waiting: " + JSON.stringify(read("ses_1").waiting))
emit({ type: "permission.replied", data: { sessionID: "ses_1", requestID: "p1", reply: "once" } }); await tick()
check(read("ses_1").waiting === null, "permission answered")
emit({ type: "session.execution.succeeded", data: { sessionID: "ses_1" } }); await tick()
s = read("ses_1")
check(!s.working && s.replyId === "msg_1" && s.spoken.turnId === "msg_1" && s.replyText === "Two files changed.", "turn done: " + JSON.stringify([s.replyId, s.spoken, s.replyText]))
fs.writeFileSync(path.join(home, "inbox", "ses_1.json"), JSON.stringify({ id: "d1", text: "Now the docs, please." }))
await tick(1300)
check(prompts.length === 1 && prompts[0].text === "Now the docs, please." && prompts[0].delivery === "queue", "dictation submitted")
check(!fs.existsSync(path.join(home, "inbox", "ses_1.json")), "inbox picked up")
await hooks.prompt({ sessionID: "ses_1", messageID: "msg_2", prompt: { text: "$orb off" } })
check(!fs.existsSync(path.join(home, "joined", "ses_1.json")) && !fs.existsSync(path.join(home, "sessions", "ses_1.json")), "$orb off leaves")
await cleanup()
fs.rmSync(work, { recursive: true, force: true })
process.exit()
