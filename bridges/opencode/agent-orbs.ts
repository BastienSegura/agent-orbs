// Agent orbs: the OpenCode bridge (OpenCode V2 plugin API; see docs/protocol.md).
//
// Install: python -m agent_orbs.connect opencode (copies this file to
// ~/.config/opencode/plugins/). A session joins with `$orb` (or `$orb Some
// name`, `$orb "Some name"`) and leaves with `$orb off`. While joined, this
// plugin keeps sessions/<id>.json in the orb data folder up to date, adds the
// orb instructions to the session's model calls, gives the model the orb_say
// tool for its spoken version, and submits dictated text as the user's prompt.

import { Plugin } from "@opencode/plugin"
import { execFile } from "node:child_process"
import { promises as fs } from "node:fs"
import os from "node:os"
import path from "node:path"

const TOOL = "orb_say"
const HEARTBEAT_MS = 15_000
const APP_ALIVE_MS = 8_000

const FALLBACK = `# Agent orb (spoken answers)

The user follows this session through a floating orb. At the end of every turn, as your last step before the final written reply, call the \`${TOOL}\` tool once with a spoken version of your answer: 1 to 3 short sentences of plain spoken English, with no markdown, paths, code, URLs or IDs. Lead with the outcome. On your first call, also pass \`title\`: 1 to 3 words naming the session's project or general area, not the task of the moment.`

type Waiting = { what: string; since: number; question?: string; options?: string[]; detail?: string }
type Orb = {
  name: string
  modelTitle: string
  autoTitle: string
  cwd: string
  working: boolean
  waiting: Waiting | null
  lastPrompt: string
  turnId: string
  replyId: string | null
  replyText: string
  spoken: { turnId: string; text: string } | null
  greet: boolean // the user just typed $orb: acknowledge once
  delivering: boolean
}

function dataRoot(): string {
  if (process.env.AGENT_ORBS_HOME) return process.env.AGENT_ORBS_HOME
  if (process.platform === "win32") {
    return path.join(process.env.LOCALAPPDATA || path.join(os.homedir(), "AppData", "Local"), "AgentOrbs")
  }
  if (process.platform === "darwin") return path.join(os.homedir(), "Library", "Application Support", "AgentOrbs")
  return path.join(process.env.XDG_DATA_HOME || path.join(os.homedir(), ".local", "share"), "agent-orbs")
}

const ROOT = dataRoot()
const file = (...parts: string[]) => path.join(ROOT, ...parts)
const STARTED = Math.round(Date.now() - process.uptime() * 1000) / 1000 // this process's start, epoch s

async function readJson(p: string): Promise<any> {
  try {
    return JSON.parse(await fs.readFile(p, "utf8"))
  } catch {
    return undefined
  }
}

async function writeJson(p: string, value: unknown): Promise<void> {
  await fs.mkdir(path.dirname(p), { recursive: true })
  const tmp = `${p}.${process.pid}.tmp`
  await fs.writeFile(tmp, JSON.stringify(value, null, 1), "utf8")
  await fs.rename(tmp, p)
}

async function exists(p: string): Promise<boolean> {
  return fs.access(p).then(() => true, () => false)
}

function parseOrb(raw: string): { leave: boolean; name: string } | undefined {
  const text = raw.replace(/\bdollar\s+orb\b/gi, "$orb") // dictated
  if (!/(^|\s)\$orb\b/i.test(text)) return undefined
  if (/(^|\s)\$orb\s+off\b/i.test(text)) return { leave: true, name: "" }
  const quoted = text.match(/\$orb\s+["“']([^"”'\n]{1,40})["”']/i)?.[1]
  if (quoted) return { leave: false, name: quoted.trim() }
  const rest = text.trim().match(/^\$orb(?:\s+(.+?))?[.!]?$/is)?.[1]?.trim() ?? ""
  const words = rest ? rest.split(/\s+/) : []
  const isName = words.length > 0 && words.length <= 4 && !rest.includes("\n") && rest.length <= 40
  return { leave: false, name: isName ? rest : "" }
}

// What a permission request is about, in a few plain words.
function permissionDetail(action: string, resources: readonly string[]): string {
  const first = String(resources?.[0] ?? "").trim()
  const verb = action.toLowerCase()
  if (verb.includes("bash") || verb.includes("shell")) return first ? `run ${first.split(/\s+/)[0]}` : "run a command"
  if (verb.includes("edit") || verb.includes("write") || verb.includes("patch")) {
    return first ? `edit ${path.basename(first)}` : "edit files"
  }
  if (verb.includes("fetch")) return first ? `open a page on ${first.replace(/^[a-z]+:\/\//i, "").split("/")[0]}` : "open a web page"
  return `use ${action.replace(/[_.]/g, " ")}`
}

async function instructions(): Promise<string> {
  const config = await readJson(file("config.json"))
  const known = await readJson(file("instructions.json"))
  const profile = typeof config?.profile === "string" ? config.profile : "butler"
  const text = known?.profiles?.[profile] ?? known?.profiles?.butler
  return typeof text === "string" ? text : FALLBACK
}

async function launchCommand(): Promise<string[] | undefined> {
  const launch = await readJson(file("launch.json"))
  return Array.isArray(launch?.launch) && launch.launch.length ? launch.launch.map(String) : undefined
}

let lastLaunch = 0

async function ensureApp(): Promise<void> {
  const now = Date.now()
  const alive = Number((await fs.readFile(file("app-alive"), "utf8").catch(() => "0")).trim()) || 0
  if (now - alive < APP_ALIVE_MS || now - lastLaunch < 20_000) return
  lastLaunch = now
  const argv = await launchCommand()
  if (!argv) return
  // the launcher starts the app detached and returns at once
  await new Promise<void>(resolve => execFile(argv[0], argv.slice(1), { timeout: 15_000, windowsHide: true }, () => resolve()))
}

export default Plugin.define({
  id: "agent-orbs",
  setup: async (ctx: any) => {
    const orbs = new Map<string, Orb>()

    const fresh = (cwd = ""): Orb => ({
      name: "", modelTitle: "", autoTitle: "", cwd, working: false, waiting: null, lastPrompt: "",
      turnId: "", replyId: null, replyText: "", spoken: null, greet: false, delivering: false,
    })

    async function save(sid: string): Promise<void> {
      const orb = orbs.get(sid)
      if (!orb) return
      const cwd = orb.cwd || ctx.location?.directory || ""
      await writeJson(file("sessions", `${sid}.json`), {
        id: sid,
        agent: "opencode",
        title: orb.name || orb.modelTitle || orb.autoTitle,
        folder: path.basename(cwd.replace(/[\\/]+$/, "")),
        cwd,
        pid: process.pid,
        pidStarted: STARTED,
        dictation: "inbox",
        working: orb.working,
        waiting: orb.waiting,
        lastPrompt: orb.lastPrompt.slice(0, 6000),
        replyId: orb.replyId,
        replyText: orb.replyText.slice(0, 12_000),
        spoken: orb.spoken,
        heartbeat: Date.now(),
      }).catch(() => undefined)
    }

    async function sessionInfo(sid: string, orb: Orb): Promise<void> {
      try {
        const info = await ctx.session.get({ sessionID: sid })
        if (typeof info?.title === "string") orb.autoTitle = info.title
        const dir = info?.location?.directory ?? info?.directory
        if (typeof dir === "string" && dir) orb.cwd = dir
      } catch {
        // the plugin's own folder stands in
      }
    }

    async function join(sid: string, name: string): Promise<Orb> {
      const orb = orbs.get(sid) ?? fresh()
      if (name) orb.name = name
      orbs.set(sid, orb)
      await writeJson(file("joined", `${sid}.json`), { id: sid, name: orb.name, cwd: orb.cwd, at: Date.now() })
      await sessionInfo(sid, orb)
      await save(sid)
      void ensureApp()
      return orb
    }

    async function leave(sid: string): Promise<void> {
      orbs.delete(sid)
      await fs.rm(file("joined", `${sid}.json`), { force: true })
      await fs.rm(file("sessions", `${sid}.json`), { force: true })
    }

    // A session that joined in an earlier run of OpenCode, or in another of its processes.
    async function known(sid: string): Promise<Orb | undefined> {
      if (orbs.has(sid)) return orbs.get(sid)
      const record = await readJson(file("joined", `${sid}.json`))
      if (!record) return undefined
      const orb = fresh()
      orb.name = typeof record.name === "string" ? record.name : ""
      orbs.set(sid, orb)
      await sessionInfo(sid, orb)
      return orb
    }

    async function lastReply(sid: string): Promise<string> {
      try {
        const messages: any[] = await ctx.session.context({ sessionID: sid })
        const last = [...(messages ?? [])].reverse().find(m => m?.type === "assistant")
        const parts: any[] = Array.isArray(last?.content) ? last.content : []
        let reply: string[] = [] // the text written after the last tool call
        for (const part of parts) {
          if (part?.type === "tool") reply = []
          else if (part?.type === "text" && String(part.text ?? "").trim()) reply.push(String(part.text).trim())
        }
        return reply.join("\n\n")
      } catch {
        return ""
      }
    }

    // The user's prompts: $orb, $orb off, and what the card shows while working.
    await ctx.session.hook("prompt", async (ev: any) => {
      const sid = String(ev.sessionID)
      const text = String(ev.prompt?.text ?? "")
      const orb = parseOrb(text)
      if (orb?.leave) return leave(sid)
      const state = orb ? await join(sid, orb.name) : await known(sid)
      if (!state) return
      if (orb) state.greet = true
      else state.lastPrompt = text.trim()
      state.turnId = String(ev.messageID ?? Date.now())
      state.working = true
      state.waiting = null
      await save(sid)
    })

    // The orb instructions travel with every model call of a joined session;
    // other sessions don't see the tool.
    await ctx.session.hook("context", async (ev: any) => {
      const sid = String(ev.sessionID)
      const state = await known(sid)
      if (!state) {
        for (const key of Object.keys(ev.tools ?? {})) if (new RegExp(`(^|[._:/-])${TOOL}$`).test(key)) delete ev.tools[key]
        return
      }
      let text = await instructions()
      if (state.greet) text += "\n\nThe user has just given this session an orb ($orb). Acknowledge it in one short line."
      ev.system.push({ type: "text", text })
    })

    await ctx.tool.transform((tools: any) => {
      tools.add({
        name: TOOL,
        options: { codemode: false },
        description:
          "Hands the floating orb a short spoken version of your final answer (1-3 plain sentences, written for the ear). The orb plays it only when the user clicks. Call it once per turn, as your last step before the written reply.",
        input: {
          type: "object",
          properties: {
            text: { type: "string", description: "The spoken version: plain words, no markdown, paths, code, URLs or IDs." },
            title: { type: "string", description: "2-5 words naming the session's topic; on the first call or when the topic changes." },
          },
          required: ["text"],
          additionalProperties: false,
        },
        execute: async (input: any, context: any) => {
          const sid = String(context.sessionID)
          const state = await known(sid)
          const text = String(input?.text ?? "").trim()
          if (!state) return { content: "This session has no orb right now; nothing was sent." }
          if (!text) return { content: "Nothing was sent: the spoken text was empty." }
          if (typeof input?.title === "string" && input.title.trim()) state.modelTitle = input.title.trim().slice(0, 60)
          state.spoken = { turnId: state.turnId || "pending", text: text.slice(0, 1200) }
          await save(sid)
          return { content: "Handed to the orb. It plays only when the user clicks it; nothing has been heard yet." }
        },
      })
    })

    // Lifecycle events: working, finished, waiting on the user, deleted.
    const events = [
      "session.execution.started", "session.execution.succeeded", "session.execution.failed",
      "session.execution.interrupted", "permission.asked", "permission.replied",
      "form.created", "form.replied", "form.cancelled", "session.deleted",
    ]
    void (async () => {
      for await (const event of ctx.event.subscribe({ types: events })) {
        try {
          const data: any = event?.data ?? event?.properties ?? {}
          const sid = String(data.sessionID ?? data.form?.sessionID ?? "")
          if (!sid) continue
          if (event.type === "session.deleted") {
            if (orbs.has(sid)) await leave(sid)
            continue
          }
          const state = await known(sid)
          if (!state) continue
          switch (event.type) {
            case "session.execution.started":
              state.working = true
              break
            case "session.execution.succeeded":
              state.working = false
              state.waiting = null
              state.greet = false
              state.replyId = state.turnId || String(Date.now())
              state.replyText = await lastReply(sid)
              if (state.spoken?.turnId === "pending") state.spoken.turnId = state.replyId
              break
            case "session.execution.failed":
            case "session.execution.interrupted":
              state.working = false
              state.waiting = null
              break
            case "permission.asked":
              state.waiting = { what: "permission prompt", since: Date.now(), detail: permissionDetail(String(data.action ?? ""), data.resources ?? []) }
              break
            case "form.created": {
              const field = Array.isArray(data.form?.fields) ? data.form.fields[0] : undefined
              const question = String(field?.label ?? field?.title ?? field?.question ?? data.form?.title ?? "")
              const options = Array.isArray(field?.options) ? field.options.map((o: any) => String(o?.label ?? o?.value ?? o)).filter(Boolean) : []
              state.waiting = { what: "question", since: Date.now(), question, options }
              break
            }
            default: // permission.replied, form.replied, form.cancelled
              state.waiting = null
          }
          await save(sid)
        } catch {
          // one bad event never stops the orb
        }
      }
    })()

    // Heartbeat, removal from the orb's menu, and dictated text from the inbox.
    const timer = setInterval(async () => {
      for (const sid of [...orbs.keys()]) {
        if (!(await exists(file("joined", `${sid}.json`)))) {
          await leave(sid) // removed from the orb's menu
          continue
        }
        await save(sid)
      }
      void ensureAppIfAny()
    }, HEARTBEAT_MS)

    async function ensureAppIfAny(): Promise<void> {
      if (orbs.size) await ensureApp()
    }

    const inbox = setInterval(async () => {
      for (const [sid, state] of orbs) {
        const pending = file("inbox", `${sid}.json`)
        if (state.delivering || !(await exists(pending))) continue
        state.delivering = true
        try {
          const data = await readJson(pending)
          await fs.rm(pending, { force: true })
          const text = typeof data?.text === "string" ? data.text.trim() : ""
          if (text) {
            // queued behind any running work, then run as the user's own prompt
            await ctx.session.prompt({ sessionID: sid, text, delivery: "queue" }).catch(async (err: unknown) => {
              await writeJson(file("inbox", `${sid}.failed.json`), { text, error: String(err) })
            })
          }
        } finally {
          state.delivering = false
        }
      }
    }, 1000)

    return async () => {
      clearInterval(timer)
      clearInterval(inbox)
      for (const sid of orbs.keys()) await fs.rm(file("sessions", `${sid}.json`), { force: true })
    }
  },
})
