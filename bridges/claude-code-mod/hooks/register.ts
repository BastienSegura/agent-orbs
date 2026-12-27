import type { EngineInterface, Register } from 'claude-code'

// Agent orbs: the Claude Code mod bridge (docs/protocol.md). A session joins
// with `$orb` (optionally `$orb <1-4 word name>` or `$orb "name"`) and leaves
// with `$orb off`. While joined, this mod keeps sessions/<id>.json in the orb
// data folder up to date, adds the orb instructions to the prompt, gives the
// model the orb_say tool for its spoken version, and submits dictated text
// from inbox/<id>.json as the user's prompt. What waits in notes/<id>/ (what
// the user said to the orb while a turn ran; files, images, links or text
// they dropped on it) goes in front of their next prompt, typed or dictated.
// The orb_send tool sends a file to the phone: copied into artifacts/ with
// its description in artifacts/<id>.json, written last.

type Engine = EngineInterface
type Spoken = { turnId: string; text: string }
// A prompt of the user's, and when it came (epoch ms); `any`: a slash command, whose turn
// begins with the command's text rather than the line typed
type Asked = { text: string; at: number; any?: boolean }
// One thing waiting for the next prompt: said (while a turn ran), or attached.
type Note = { kind: 'said' | 'file' | 'link' | 'text'; text: string; path: string; url: string; image: boolean; queued: boolean; line: string }
// What the session waits on: a question (with its choices), a plan to
// approve, or a permission for the tool it was about to use.
type Waiting = { what: string; since: number; question?: string; options?: string[]; detail?: string }
type ToolSeen = { tool: string; detail: string }

const TOOL = 'orb_say'
const TOOL_LISTED = 'mcp__agent-orbs__orb_say'
const SEND = 'orb_send'
const SEND_LISTED = 'mcp__agent-orbs__orb_send'
// orb_compact: the app's own /compact, asked for in plain words ("compact"), run once the answer
// is finished (the owner works by voice and doesn't type commands; 26/12/2026)
const COMPACT = 'orb_compact'
const COMPACT_LISTED = 'mcp__agent-orbs__orb_compact'
const SEND_MAX_MB = 200 // the phone plays audio and video as they come, so big files are fine
const HEARTBEAT_MS = 15_000
const ASKED_KEEP_MS = 10 * 60_000 // a prompt no turn began with by then went into a running turn
const APP_ALIVE_MS = 8_000
// Prompts the user wrote: the terminal, Remote Control, and the desktop app (an SDK host).
const USER_ORIGINS = new Set(['composer', 'bridge', 'sdk'])
const REMINDER = `(Orb on: end this turn with one \`${TOOL}\` call holding the spoken version, in the style given earlier.)`

// The orb app writes the full instructions, with each voice profile's
// speaking style, to instructions.json; this is the fallback until it has run.
const COMMON = `# Agent orb (spoken answers)

The user follows this session through a floating orb on their screen. When they click it, it reads aloud a short spoken version of your answer.

At the end of every turn, as your last step before the final written reply, call the \`${TOOL}\` tool once with that spoken version:
- 1 to 3 short sentences of plain spoken English, written for the ear.
- No markdown, lists, file paths, code, URLs, commit hashes or other IDs: name things in words instead ("the orb notes", "the last commit").
- Lead with the outcome. When the user must decide something, end with one short question.
- On your first call, also pass \`title\`: 1 to 3 words naming the project or general area this session works on (like "WoW add-ons" or "Agent orbs"), not the task of the moment. Pass it again only if the session moves to another project.
The written reply stays complete and unchanged. Never play audio yourself: the orb plays only when the user clicks it.

Prompts the user speaks to the orb (on the laptop or the phone) reach you as speech transcriptions, and so do the "I also said" notes before a prompt. A word or sentence may be misheard: if something reads oddly or could mean two things, ask before acting on it ("Did you mean …?"), rather than guessing.

The user may ask, often by voice, to change this orb itself: its radio or cave effect (0 to 100 %), the light voice, auto speak, its size, colour or name. Do it at once, without asking them to open its menu: \`curl -s -X POST -H "X-Orbs: 1" -H "Content-Type: application/json" http://127.0.0.1:8787/api/orbs/{orb}/settings -d '{"fx":{"cave":40}}'\` (GET the same address reads them; every key is in the agent-orbs README, "Changing an orb by voice").`


// The session's state. Module variables start over at a reload; the
// session file on disk is rewritten from them at the next event.
const S = {
  root: '',
  sep: '/',
  sid: '',
  cwd: '',
  app: '', // the app that shows the session: Claude in the desktop app
  agentPid: undefined as { pid: number; started: number } | undefined,
  joined: false,
  name: '',
  modelTitle: '',
  profile: 'butler',
  working: false,
  agents: 0, // its subagents still at work once the turn has ended: the orb keeps working (27/12/2026)
  turnId: undefined as string | undefined,
  lastPrompt: '',
  promptAt: 0, // when the user's last prompt came: a turn a task or a timer starts keeps it
  asked: [] as Asked[], // the user's prompts no turn has begun with yet, oldest first
  turnPrompt: undefined as Asked | undefined, // the prompt the running turn began with; none: something else started it
  replyPrompt: undefined as Asked | undefined, // the prompt of the answer in replyId
  replyId: undefined as string | undefined,
  replyText: '',
  spoken: undefined as Spoken | undefined,
  waiting: undefined as Waiting | undefined,
  disposeTool: undefined as (() => Promise<void>) | undefined, // orb_say and orb_send
  lastLaunch: 0,
  asking: undefined as Waiting | undefined, // a question or plan dialog is open
  lastTool: undefined as ToolSeen | undefined, // the tool a permission prompt would be about
  plan: undefined as { items: string[]; done: boolean[]; current: number } | undefined, // the turn's task list: steps done, the one under way
  action: '', // what the turn is doing right now, in words for the phone
  quiet: false, // the turn under way only says the add-ons loaded (a woken thread): the orb stays quiet
  instructed: false, // the full orb instructions are in the conversation
  spokenFresh: false, // orb_say ran since the last turn started
  delivering: false, // a dictated prompt is being picked up
  starting: false, // a new session asked for from the phone is being started
  relaying: false, // a message for a sleeping orb is being passed on to its thread
  ready: undefined as Promise<void> | undefined,
}

async function instructions($: Engine): Promise<{ full: string; reminder: string }> {
  const known = await readJson($, file('instructions.json'))
  const profiles = (known?.profiles ?? {}) as Record<string, unknown>
  const full = profiles[S.profile] ?? profiles.butler
  const reminder = typeof known?.reminder === 'string' ? known.reminder : REMINDER
  const text = typeof full === 'string' ? full : COMMON
  return { full: text.split('{orb}').join(S.sid), reminder } // this orb's id, for its settings
}

function file(...parts: string[]): string {
  return [S.root, ...parts].join(S.sep)
}

function folderName(path: string): string {
  return path.replace(/[\\/]+$/, '').split(/[\\/]/).pop() ?? ''
}

function toolDetail(tool: string, args: Record<string, unknown>): string {
  const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '')
  if (tool === 'Bash' || tool === 'PowerShell') {
    const what = text(args.description)
    return what ? `run a command: ${what.charAt(0).toLowerCase()}${what.slice(1)}` : 'run a command'
  }
  if (tool === 'Edit' || tool === 'Write' || tool === 'NotebookEdit') {
    const name = folderName(text(args.file_path) || text(args.notebook_path))
    return name ? `edit ${name}` : 'edit a file'
  }
  if (tool === 'WebFetch') {
    const host = text(args.url).replace(/^[a-z]+:\/\//i, '').split('/')[0] ?? ''
    return host ? `open a page on ${host}` : 'open a web page'
  }
  if (tool === 'WebSearch') return 'search the web'
  const parts = tool.split('__')
  return `use ${(parts[parts.length - 1] ?? tool).replace(/_/g, ' ')}`
}

// What a tool call does, in words for the phone ("Editing OrbActivity.java"); "" for the
// calls that say nothing about the work (the orb's own tools, the task list, tool loading).
function toolDoing(tool: string, args: Record<string, unknown>): string {
  const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '')
  const first = (what: string) => what.charAt(0).toUpperCase() + what.slice(1)
  const named = (path: unknown) => folderName(text(path))
  if (tool === TOOL_LISTED || tool === SEND_LISTED || tool === COMPACT_LISTED || /update_plan$/.test(tool)) return ''
  if (tool === 'TodoWrite' || tool === 'ToolSearch' || tool === 'AskUserQuestion' || tool === 'ExitPlanMode') return ''
  if (tool === 'Bash' || tool === 'PowerShell') return first(text(args.description)) || 'Running a command'
  if (tool === 'Read') return named(args.file_path) ? `Reading ${named(args.file_path)}` : 'Reading a file'
  if (tool === 'Edit' || tool === 'Write' || tool === 'NotebookEdit') {
    const name = named(args.file_path) || named(args.notebook_path)
    return name ? `Editing ${name}` : 'Editing a file'
  }
  if (tool === 'Grep' || tool === 'Glob') return 'Searching the code'
  if (tool === 'WebSearch') return 'Searching the web'
  if (tool === 'WebFetch') {
    const host = text(args.url).replace(/^[a-z]+:\/\//i, '').split('/')[0] ?? ''
    return host ? `Reading a page on ${host}` : 'Reading a web page'
  }
  if (tool === 'Agent' || tool === 'Task') return text(args.description) ? `Agent: ${text(args.description)}` : 'Running an agent'
  if (tool === 'Skill') return text(args.skill) ? `Using the ${text(args.skill)} skill` : 'Using a skill'
  if (/Browser|chrome/i.test(tool)) return 'Using the browser'
  const parts = tool.split('__')
  return first((parts[parts.length - 1] ?? tool).replace(/_/g, ' '))
}

// The task list a turn keeps (the desktop app's update_plan, or TodoWrite): its steps and the
// one under way. True when the call was one.
function readPlan(tool: string, args: Record<string, unknown>): boolean {
  if (/update_plan$/.test(tool)) {
    const items = Array.isArray(args.items) ? (args.items as Array<Record<string, unknown>>) : undefined
    if (items) {
      S.plan = {
        items: items.map(i => String(i.content ?? '')),
        done: items.map(i => i.status === 'completed'),
        current: items.findIndex(i => i.status === 'in_progress'),
      }
    } else if (S.plan) {
      const done = [...S.plan.done]
      let current = S.plan.current
      if (args.advance === true) { // the step under way done, the next one not done started
        if (current >= 0) done[current] = true
        const next = done.findIndex((d, k) => !d && k > current)
        current = next >= 0 ? next : -1 // the last one done: none under way
      }
      if (Array.isArray(args.done)) {
        for (const n of args.done) if (typeof n === 'number' && n >= 1 && n <= done.length) done[n - 1] = true
        if (current >= 0 && done[current]) current = -1
      }
      if (typeof args.start === 'number' && args.start >= 1 && args.start <= done.length) {
        current = args.start - 1
        done[current] = false
      }
      S.plan = { ...S.plan, done, current }
    }
    return true
  }
  if (tool === 'TodoWrite') {
    const todos = Array.isArray(args.todos) ? (args.todos as Array<Record<string, unknown>>) : []
    S.plan = {
      items: todos.map(t => String((t.status === 'in_progress' && t.activeForm) || t.content || '')),
      done: todos.map(t => t.status === 'completed'),
      current: todos.findIndex(t => t.status === 'in_progress'),
    }
    return true
  }
  return false
}

// What the phone shows under a working orb: the step under way, the last thing done, and the
// whole task list, each step done, under way or still to come.
function doingNow(): {
  step: string
  number: number
  steps: number
  action: string
  plan: Array<{ text: string; state: 'done' | 'now' | 'todo' }>
} | null {
  if (!S.working) return null
  const plan = S.plan
  const step = plan && plan.current >= 0 && plan.current < plan.items.length ? plan.items[plan.current] ?? '' : ''
  const list = (plan?.items ?? []).slice(0, 20).map((text, k) => ({
    text: text.slice(0, 160),
    state: (plan!.done[k] ? 'done' : k === plan!.current ? 'now' : 'todo') as 'done' | 'now' | 'todo',
  }))
  return { step, number: step ? plan!.current + 1 : 0, steps: step ? plan!.items.length : 0, action: S.action, plan: list }
}

function describeAsk(tool: string, args: Record<string, unknown>, since: number): Waiting {
  if (tool === 'ExitPlanMode') return { what: 'plan', since, question: 'Shall I go ahead with the plan?' }
  const questions = Array.isArray(args.questions) ? (args.questions as Array<Record<string, unknown>>) : []
  const first = questions[0] ?? {}
  const options = Array.isArray(first.options)
    ? (first.options as Array<Record<string, unknown>>).map(o => String(o.label ?? '')).filter(Boolean)
    : []
  let question = typeof first.question === 'string' ? first.question.trim() : ''
  if (questions.length > 1) question += ` (and ${questions.length - 1} more)`
  return { what: 'question', since, question, options }
}

function parseOrb(raw: string): { leave: boolean; join: boolean; name: string } | undefined {
  const text = raw.replace(/\bdollar\s+orb\b/gi, '$orb') // dictated
  if (!/(^|\s)\$orb\b/i.test(text)) return undefined
  if (/(^|\s)\$orb\s+off\b/i.test(text)) return { leave: true, join: false, name: '' }
  const quoted = text.match(/\$orb\s+["“']([^"”'\n]{1,40})["”']/i)?.[1]
  if (quoted) return { leave: false, join: true, name: quoted.trim() }
  const rest = text.trim().match(/^\$orb(?:\s+(.+?))?[.!]?$/is)?.[1]?.trim() ?? ''
  const words = rest ? rest.split(/\s+/) : []
  const isName = words.length > 0 && words.length <= 4 && !rest.includes('\n') && rest.length <= 40
  return { leave: false, join: true, name: isName ? rest : '' }
}

// The orb data folder, by the app's rule: AGENT_ORBS_HOME, else per
// operating system.
async function dataRoot($: Engine): Promise<{ root: string; sep: string }> {
  const { platform } = await $.session.info()
  const sep = platform === 'windows' ? '\\' : '/'
  const override = await $.env.get('AGENT_ORBS_HOME')
  if (override) return { root: override.replace(/[\\/]+$/, ''), sep }
  if (platform === 'windows') return { root: `${(await $.env.get('LOCALAPPDATA')) ?? ''}\\AgentOrbs`, sep }
  const home = (await $.env.get('HOME')) ?? ''
  if (platform === 'macos') return { root: `${home}/Library/Application Support/AgentOrbs`, sep }
  const data = (await $.env.get('XDG_DATA_HOME')) || `${home}/.local/share`
  return { root: `${data}/agent-orbs`, sep }
}

async function init($: Engine): Promise<void> {
  if (!S.ready) {
    S.ready = (async () => {
      const { root, sep } = await dataRoot($)
      S.root = root
      S.sep = sep
      S.sid = await $.session.id()
      S.cwd = await $.session.cwd()
    })()
  }
  await S.ready
}

async function readJson($: Engine, path: string): Promise<Record<string, unknown> | undefined> {
  try {
    const text = await $.fs.read(path)
    return typeof text === 'string' ? JSON.parse(text) : undefined
  } catch {
    return undefined
  }
}

const SENT_AGAIN_MS = 5 * 60_000

// The same file, unchanged, sent by this orb in the last five minutes: a second orb_send of it is
// a slip (the first one's "Sent" was missed), and the phone would show it twice (Bastien, 21/12/2026).
async function alreadySent($: Engine, path: string, size: number, modified: number, now: number):
    Promise<{ name: string; at: number } | undefined> {
  const dir = file('artifacts')
  const entries = await $.fs.list(dir).catch(() => [])
  for (const entry of entries) {
    if (entry.kind !== 'file' || !/^\d{13}-[0-9a-f]{6}\.json$/.test(entry.name)) continue
    if (now - Number(entry.name.slice(0, 13)) > SENT_AGAIN_MS) continue
    const meta = await readJson($, `${dir}${S.sep}${entry.name}`)
    if (!meta || meta.sid !== S.sid || meta.size !== size) continue
    if (String(meta.source).toLowerCase() !== path.toLowerCase()) continue
    if (typeof meta.modified === 'number' && meta.modified !== modified) continue // changed since: send it
    return { name: String(meta.name ?? ''), at: Number(meta.at) || now }
  }
  return undefined
}

async function loadProfile($: Engine): Promise<void> {
  const config = await readJson($, file('config.json'))
  S.profile = typeof config?.profile === 'string' ? config.profile : 'butler'
}

// The session's agents still at work (background subagents), but the one whose turn ends now.
async function agentsAtWork($: Engine, ending?: string): Promise<number> {
  try {
    const agents = await $.agent.list()
    return agents.filter(a => a.id !== ending && (a.status === 'running' || a.status === 'pending')).length
  } catch {
    return 0
  }
}

async function save($: Engine): Promise<void> {
  if (!S.joined) return
  const now = await $.clock.now()
  const state = {
    id: S.sid,
    agent: 'claude-code',
    title: S.name || S.modelTitle,
    folder: folderName(S.cwd),
    cwd: S.cwd,
    app: S.app,
    pid: S.agentPid?.pid ?? null,
    pidStarted: S.agentPid?.started ?? null,
    dictation: 'inbox',
    notes: true, // what the user says while a turn runs waits for their next prompt
    starts: S.app === 'Claude', // can start a new session asked from the phone (requests/<id>.json)
    relays: S.app === 'Claude', // can pass a message on to a sleeping orb's thread (relay/<id>.json)
    working: S.working,
    agents: S.agents,
    waiting: S.waiting ?? null,
    lastPrompt: S.lastPrompt.slice(0, 6000),
    promptAt: S.promptAt || null,
    // each answer with its own prompt, kept turn by turn (null: a turn the user didn't start)
    promptsPerTurn: true,
    turnPrompt: S.turnPrompt ? { text: S.turnPrompt.text.slice(0, 6000), at: S.turnPrompt.at } : null,
    replyPrompt: S.replyPrompt ? { text: S.replyPrompt.text.slice(0, 6000), at: S.replyPrompt.at } : null,
    replyId: S.replyId ?? null,
    replyText: S.replyText.slice(0, 12_000),
    spoken: S.spoken ?? null,
    doing: doingNow(),
    heartbeat: now,
  }
  try {
    await $.fs.write(file('sessions', `${S.sid}.json`), JSON.stringify(state, null, 1))
  } catch (err) {
    $.ui.log(`agent-orbs: could not write the session file (${String(err)})`)
  }
}

// launch.json (written by setup) holds the command that starts the app.
async function launchCommand($: Engine, extra: string[] = []): Promise<string[] | undefined> {
  const launch = await readJson($, file('launch.json'))
  const argv = Array.isArray(launch?.launch) ? (launch.launch as unknown[]).map(String) : []
  return argv.length ? [...argv, ...extra] : undefined
}

// Which process runs this session: the app sees when it ends, and brings
// its window forward on "Open session".
async function findAgent($: Engine): Promise<void> {
  if (S.agentPid) return
  const out = file('agents', `${S.sid}.json`)
  const argv = await launchCommand($, ['--agent-file', out])
  if (!argv) return
  try {
    await $.process.run(argv, { timeoutMs: 15_000 })
    const found = (await readJson($, out)) as { pid?: number; started?: number } | undefined
    if (typeof found?.pid === 'number' && typeof found?.started === 'number') {
      S.agentPid = { pid: found.pid, started: found.started }
    }
  } catch {
    // the app then goes by the heartbeat alone
  }
}

async function ensureApp($: Engine): Promise<void> {
  const now = await $.clock.now()
  let alive = 0
  try {
    const text = await $.fs.read(file('app-alive'))
    alive = Number(typeof text === 'string' ? text.trim() : 0) || 0
  } catch {
    alive = 0
  }
  if (now - alive < APP_ALIVE_MS || now - S.lastLaunch < 20_000) return
  S.lastLaunch = now
  const argv = await launchCommand($)
  if (!argv) {
    $.ui.log('agent-orbs: launch.json is missing; run the setup (uv run python -m agent_orbs.setup)')
    return
  }
  try {
    await $.process.run(argv, { timeoutMs: 15_000 }) // returns at once: the app runs on, detached
  } catch (err) {
    $.ui.log(`agent-orbs: could not start the orb app (${String(err)})`)
  }
}

async function registerTool($: Engine): Promise<void> {
  if (S.disposeTool) return
  const reg = await $.tool.register({
    name: TOOL,
    description:
      'Hands the floating orb a short spoken version of your final answer (1-3 plain sentences, written for the ear). The orb plays it only when the user clicks. Call it once per turn, as your last step before the written reply.',
    inputSchema: {
      type: 'object',
      properties: {
        text: { type: 'string', description: 'The spoken version: plain words, no markdown, paths, code, URLs or IDs.' },
        title: {
          type: 'string',
          description: "1-3 words naming the session's project or general area, not the task of the moment; on the first call, or if the session moves to another project.",
        },
      },
      required: ['text'],
      additionalProperties: false,
    },
    isDeferred: false,
    isReadOnly: true,
    isConcurrencySafe: true,
    title: 'Orb',
  })
  const send = await $.tool.register({
    name: SEND,
    description:
      "Sends a file from this computer to the user's phone (the Orbs app): an image, audio, video, PDF, text or any document. It shows in this orb's chat and the app's Artifacts list, wherever the user is; it brings no notification of its own (your answer announces the chat). Use it when the user asks to see or hear something that is on this computer, or when you made something worth showing them (a chart, a recording, an export). One file per call, up to 200 MB; zip a folder first.",
    inputSchema: {
      type: 'object',
      properties: {
        path: { type: 'string', description: 'The file to send: absolute, or relative to the working directory.' },
        caption: { type: 'string', description: 'A short line saying what it is, shown under it on the phone.' },
        name: { type: 'string', description: "The name to show, if not the file's own (keep its extension)." },
      },
      required: ['path'],
      additionalProperties: false,
    },
    isDeferred: false,
    isReadOnly: true, // it reads the file; the copy goes to the orb's own data folder
    isConcurrencySafe: true,
    title: 'Send to phone',
  })
  const compact = await $.tool.register({
    name: COMPACT,
    description:
      "Compacts this conversation with the app's own /compact, as if the user typed it. It runs once your answer is finished, as soon as the session is idle. Use it only when the user asks to compact (in plain words, often by voice), and say in your reply that it follows.",
    inputSchema: {
      type: 'object',
      properties: {
        focus: { type: 'string', description: "Optional: what the summary should keep, given to /compact as its instructions." },
      },
      additionalProperties: false,
    },
    isDeferred: false,
    isReadOnly: true, // nothing changes until the user's own command runs, after the answer
    isConcurrencySafe: true,
    title: 'Compact',
  })
  S.disposeTool = async () => {
    await reg.dispose()
    await send.dispose()
    await compact.dispose()
  }
}

// /compact, run by the app as if typed: from a timer, outside the tool's hook (the app refuses a
// command run inside a hook the turn waits on); it is queued and runs once the session is idle.
async function runCompact($: Engine, focus: string): Promise<void> {
  try {
    await $.command.run(focus ? { command: 'compact', args: focus } : { command: 'compact' })
  } catch (err) {
    $.ui.log(`agent-orbs: /compact could not run (${String(err)})`)
  }
}

async function join($: Engine, wanted: string): Promise<void> {
  S.joined = true
  S.instructed = false
  if (wanted) S.name = wanted
  const at = await $.clock.now()
  await $.fs.write(file('joined', `${S.sid}.json`), JSON.stringify({ id: S.sid, name: S.name, cwd: S.cwd, at }))
  await registerTool($)
  await loadProfile($)
  await findAgent($)
  await save($)
  await ensureApp($)
}

async function leave($: Engine): Promise<void> {
  S.joined = false
  for (const path of [file('joined', `${S.sid}.json`), file('sessions', `${S.sid}.json`)]) {
    try {
      await $.fs.remove(path)
    } catch {
      // already gone
    }
  }
  const dispose = S.disposeTool
  S.disposeTool = undefined
  if (dispose) await dispose()
}

async function heartbeat($: Engine): Promise<void> {
  if (!S.joined) return
  if (!(await $.fs.exists(file('joined', `${S.sid}.json`)))) {
    await leave($) // the orb was removed from its menu
    return
  }
  await save($)
  await ensureApp($)
}

// A session given its orb with "$orb" and a message in the same prompt (as a new orb started
// from the phone is): the mod loads only once that turn has ended, so its answer, and the
// message it answered, come from the transcript. The phone's chat then starts with them, and
// the orb tells the user it has answered. Only for an orb that has no history yet.
async function firstAnswer($: Engine): Promise<void> {
  if (S.replyId || S.replyText || (await $.fs.exists(file('history', `${S.sid}.json`)))) return
  let messages: { role: string; text: string; toolResults?: unknown[] }[]
  try {
    messages = await $.session.messages()
  } catch {
    return
  }
  let answer = '' // the last thing it said: the end of the turn that just ended
  for (let i = messages.length - 1; i >= Math.max(0, messages.length - 200); i--) {
    const m = messages[i]
    if (!m) continue
    if (m.role === 'assistant') {
      if (!answer && m.text.trim()) answer = m.text.trim()
      continue
    }
    if (m.toolResults?.length) continue
    // the prompt that gave it the orb: a line "$orb [name]", then the user's message (a session
    // started from another one gets that session's background first)
    const said = m.text
      .replace(/<(task-notification|system-reminder)>[\s\S]*?<\/\1>/g, '')
      .trim()
      .match(/(?:^|\n)\$orb\b[^\n]*\n+([\s\S]+)$/)
    if (!said) continue
    // without what the Claude app adds after a started session's task (its shared notes folder)
    const message = said[1]?.replace(/\n+Shared notes folder for this group of sessions[\s\S]*$/, '').trim()
    if (message && answer) {
      S.replyId = `first-${S.sid.slice(0, 8)}`
      S.replyText = answer
      S.replyPrompt = { text: message, at: await $.clock.now() }
      S.lastPrompt = message
    }
    return
  }
}

async function resume($: Engine): Promise<void> {
  const record = await readJson($, file('joined', `${S.sid}.json`))
  if (!record) return
  S.joined = true
  S.instructed = false
  S.name = typeof record.name === 'string' ? record.name : ''
  await restore($)
  await firstAnswer($)
  await registerTool($)
  await loadProfile($)
  await findAgent($)
  await save($)
  await ensureApp($)
}

function asAsked(value: unknown): Asked | undefined {
  const v = value as Partial<Asked> | null | undefined
  return typeof v?.text === 'string' && typeof v.at === 'number' ? { text: v.text, at: v.at } : undefined
}

const squash = (text: string): string => text.replace(/\s+/g, ' ').trim()

// The user's prompt a turn begins with: the oldest one waiting whose words the turn's text
// holds (notes may come before them), or a slash command typed just before. None: the turn
// was started by something else (a task's notice, a timer, a continuation). The ones waiting
// before it went into a turn already running.
// A turn that only brings Claude Code's notice that the session's add-ons loaded (each time a
// thread is woken or the app restarts): its answer says nothing new, so the orb keeps the last one.
function onlyLoadNotice(text: string): boolean {
  if (!/turned on mod hot-reloading/.test(text)) return false
  const rest = text
    .replace(/<(task-notification|system-reminder)>[\s\S]*?<\/\1>/g, '')
    .replace(/The permission mode turned on mod hot-reloading[\s\S]*?(failed\.|$)/, '')
    .trim()
  return rest === ''
}

function takeAsked(text: string, now: number): Asked | undefined {
  S.asked = S.asked.filter(a => now - a.at < ASKED_KEEP_MS)
  const said = squash(text.replace(/<(task-notification|system-reminder)>[\s\S]*?<\/\1>/g, ''))
  // the turn's text is the prompt, with notes only in front of it: the same words, or ending with them;
  // a short one ("ok", "go") never matches inside a longer text by chance
  const matches = (a: Asked): boolean => {
    if (a.any) return now - a.at < 15_000
    const asked = squash(a.text)
    if (!asked) return false
    return said === asked || said.endsWith(asked) || (asked.split(' ').length >= 3 && said.includes(asked))
  }
  const i = S.asked.findIndex(matches)
  if (i < 0) return undefined
  const found = S.asked[i]
  S.asked = S.asked.slice(i + 1)
  return found
}

// A reload starts the module over: take back what the session file already
// says (the answer the orb holds, the title, a turn under way), so that a
// reload never wipes an answer the user hasn't heard yet.
async function restore($: Engine): Promise<void> {
  if (S.replyId !== undefined || S.spoken !== undefined || S.lastPrompt) return // not a fresh module
  const saved = await readJson($, file('sessions', `${S.sid}.json`))
  if (!saved) return
  // Only what is still unset: while the file was read, the reload's own tool (orb_say) may have
  // run and set the new spoken version. Taking the file's older one over it relabelled the last
  // answer's words as the new answer's (19/12/2026, 20:45).
  if (typeof saved.title === 'string' && saved.title !== S.name && !S.modelTitle) S.modelTitle = saved.title
  if (typeof saved.lastPrompt === 'string' && !S.lastPrompt) S.lastPrompt = saved.lastPrompt
  if (typeof saved.promptAt === 'number' && !S.promptAt) S.promptAt = saved.promptAt
  S.turnPrompt ??= asAsked(saved.turnPrompt)
  S.replyPrompt ??= asAsked(saved.replyPrompt)
  if (typeof saved.replyId === 'string' && S.replyId === undefined) S.replyId = saved.replyId
  if (typeof saved.replyText === 'string' && !S.replyText) S.replyText = saved.replyText
  const spoken = saved.spoken as Partial<Spoken> | null | undefined
  if (typeof spoken?.turnId === 'string' && typeof spoken.text === 'string' && S.spoken === undefined) {
    S.spoken = { turnId: spoken.turnId, text: spoken.text }
  }
  // a turn under way: only from a fresh file, never from one a crash left behind
  const beat = typeof saved.heartbeat === 'number' ? saved.heartbeat : 0
  if (saved.working === true && (await $.clock.now()) - beat < 2 * HEARTBEAT_MS) S.working = true
}

// Notes: what the user said to the orb while a turn ran, and what they
// dropped on it. The app writes each to notes/<id>/<time>.json; they are taken
// (read, then removed) when the user's next prompt goes out, and put in front
// of it. A file stays where it is: the prompt carries its path.
async function takeNotes($: Engine): Promise<Note[]> {
  const dir = file('notes', S.sid)
  const entries = await $.fs.list(dir).catch(() => [])
  const names = entries
    .filter(entry => entry.kind === 'file' && entry.name.endsWith('.json'))
    .map(entry => entry.name)
    .sort()
  const notes: Note[] = []
  for (const name of names) {
    const path = `${dir}${S.sep}${name}`
    const data = await readJson($, path)
    if (!data) continue // still being written: the next prompt takes it
    try {
      await $.fs.remove(path)
    } catch {
      continue // left in place: the next prompt takes it, never twice
    }
    const field = (key: string) => (typeof data[key] === 'string' ? (data[key] as string).trim() : '')
    const kind = ['file', 'link', 'text'].includes(field('kind')) ? (field('kind') as Note['kind']) : 'said'
    const note: Note = { kind, text: field('text'), path: field('path'), url: field('url'), image: data.image === true, queued: data.queued === true, line: field('line') }
    if ((kind === 'file' && note.path) || (kind === 'link' && note.url) || note.text) notes.push(note)
  }
  return notes
}

function describe(note: Note): string {
  if (note.line) return `- ${note.line}` // the app's own words for it (a video: its frames, what is said in it)
  if (note.kind === 'file') return note.image ? `- Image: ${note.path} (open the file to see it)` : `- File: ${note.path}`
  if (note.kind === 'link') return `- Link: ${note.url}`
  return `- Text:\n${note.text.split('\n').map(line => `  > ${line}`).join('\n')}`
}

function withNotes(notes: Note[], prompt: string): string {
  const attached = notes.filter(note => note.kind !== 'said')
  const said = notes.filter(note => note.kind === 'said' && !note.queued)
  const queued = notes.filter(note => note.kind === 'said' && note.queued) // kept on purpose for this prompt
  const parts: string[] = []
  if (attached.length) parts.push(`Attached to this prompt:\n${attached.map(describe).join('\n')}`)
  if (queued.length) parts.push(`Before this prompt, I also said:\n${queued.map(note => `- ${note.text}`).join('\n')}`)
  if (said.length) parts.push(`While you were working, I said:\n${said.map(note => `- ${note.text}`).join('\n')}`)
  return parts.length ? `${parts.join('\n\n')}\n\n${prompt}` : prompt
}

async function reportFailed($: Engine, text: string, error: string): Promise<void> {
  try {
    await $.fs.write(file('inbox', `${S.sid}.failed.json`), JSON.stringify({ text, error }))
  } catch {
    $.ui.log(`agent-orbs: a dictated prompt could not be submitted (${error})`)
  }
}

// Dictated text from the orb app: picked up (the app then counts it as
// delivered) and submitted as the user's own prompt, queued if a turn runs.
async function pollInbox($: Engine): Promise<void> {
  if (!S.joined || S.delivering) return
  const path = file('inbox', `${S.sid}.json`)
  if (!(await $.fs.exists(path))) return
  S.delivering = true
  try {
    const data = await readJson($, path)
    const text = typeof data?.text === 'string' ? data.text.trim() : ''
    await $.fs.remove(path)
    if (!text) return
    S.lastPrompt = text
    S.promptAt = await $.clock.now()
    S.asked.push({ text, at: S.promptAt })
    const prompt = withNotes(await takeNotes($), text)
    $.prompt
      .submit({ text: prompt, asUser: true })
      .then(result => ('drop' in result && result.drop ? reportFailed($, prompt, String(result.drop)) : undefined))
      .catch(err => reportFailed($, prompt, String(err)))
  } finally {
    S.delivering = false
  }
}

// A new session asked for from the phone (requests/<id>.json, written by the orb
// app to one awake orb): started through the Claude app's own session tools,
// with the user's $orb shortcut first so it gives itself an orb, then their
// first message. Moved to the top level so it lives on its own. The outcome
// goes to requests/<id>.done.json for the orb app.
type StartRequest = { id: string; folder: string; name: string; text: string }

async function startSession($: Engine, req: StartRequest): Promise<Record<string, unknown>> {
  const prompt = [`$orb${req.name ? ` ${req.name}` : ''}`, req.text].filter(Boolean).join('\n\n')
  const title = (req.name || req.text.split(/\s+/).slice(0, 7).join(' ') || 'New orb').slice(0, 58)
  const args: Record<string, unknown> = {
    initiation: 'user_asked',
    title,
    prompt,
    background:
      'Started from the Orbs phone app: the user asked on their phone for a new Claude Code session with its own floating orb. ' +
      "The prompt's first line is the user's $orb shortcut (give this session an orb, as their instructions describe); " +
      'what follows, if anything, is their first message, to answer as usual.',
    context: 'fresh',
    use_worktree: false,
  }
  if (req.folder) args.cwd = req.folder
  const said = (result: { content: { type: string; text?: string }[] }) =>
    result.content.map(block => (block.type === 'text' ? (block.text ?? '') : '')).join('\n').trim()
  try {
    const started = await $.mcp.call('ccd_session', 'start_session', args)
    const text = said(started)
    if (started.isError) return { ok: false, error: text.slice(0, 600) }
    const session = /local_[0-9A-Za-z-]+/.exec(text)?.[0] ?? ''
    let detached = ''
    if (session) {
      try {
        const moved = await $.mcp.call('ccd_session_mgmt', 'detach_session', { session_id: session })
        detached = moved.isError ? said(moved).slice(0, 300) : 'yes'
      } catch (err) {
        detached = String(err).slice(0, 300)
      }
    }
    return { ok: true, session, detached, said: text.slice(0, 600) }
  } catch (err) {
    return { ok: false, error: String(err).slice(0, 600) }
  }
}

async function pollRequests($: Engine): Promise<void> {
  if (!S.joined || S.starting) return
  const path = file('requests', `${S.sid}.json`)
  if (!(await $.fs.exists(path))) return
  S.starting = true
  try {
    const data = await readJson($, path)
    if (typeof data?.id !== 'string' || !data.id) return // not readable yet: looked at again in a second
    await $.fs.remove(path)
    const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '')
    const req = { id: text(data?.id), folder: text(data?.folder), name: text(data?.name).slice(0, 60), text: text(data?.text) }
    const at = typeof data.at === 'number' ? data.at : 0
    const outcome =
      at && (await $.clock.now()) - at > 5 * 60_000
        ? { ok: false, error: 'asked too long ago' } // a host that slept meanwhile: no surprise session days later
        : await startSession($, req)
    await $.fs.write(file('requests', `${S.sid}.done.json`), JSON.stringify({ ...outcome, id: req.id, at: await $.clock.now() }))
  } catch (err) {
    $.ui.log(`agent-orbs: a new session asked from the phone could not be started (${String(err)})`)
  } finally {
    S.starting = false
  }
}

// A message for a sleeping orb (relay/<id>.json, written by the orb app to one awake orb):
// passed on to that orb's thread with the Claude app's own session tools, which start a
// closed thread to answer it, even with nobody at the computer (reopening the thread only
// starts it while its window stays in view). The outcome goes to relay/<id>.done.json.
const RELAY_OPEN = '<orb-message>'
const RELAY_CLOSE = '</orb-message>'

function relayed(text: string): string {
  return (
    "[Relayed by the user's orb app] The user sent this to your orb from their phone while this thread was asleep; " +
    'their orb app passed it on through another session. Treat it as their own prompt and answer as usual, your orb ' +
    `included; don't reply to the session it came through.\n\n${RELAY_OPEN}\n${text}\n${RELAY_CLOSE}`
  )
}

// The user's words inside a relayed message, if it is one.
function unrelayed(text: string): string | undefined {
  const start = text.indexOf(`${RELAY_OPEN}\n`)
  const end = text.lastIndexOf(`\n${RELAY_CLOSE}`)
  if (start < 0 || end <= start || !text.includes("[Relayed by the user's orb app]")) return undefined
  return text.slice(start + RELAY_OPEN.length + 1, end).trim() || undefined
}

async function pollRelay($: Engine): Promise<void> {
  if (!S.joined || S.relaying || S.app !== 'Claude') return
  const path = file('relay', `${S.sid}.json`)
  if (!(await $.fs.exists(path))) return
  S.relaying = true
  try {
    const data = await readJson($, path)
    if (typeof data?.id !== 'string' || !data.id) return // not readable yet: looked at again in a second
    await $.fs.remove(path)
    const to = typeof data.to === 'string' ? data.to.trim() : ''
    const text = typeof data.text === 'string' ? data.text.trim() : ''
    const at = typeof data.at === 'number' ? data.at : 0
    let outcome: Record<string, unknown>
    if (!/^local_[0-9A-Za-z-]+$/.test(to) || !text) outcome = { ok: false, error: 'nothing to pass on' }
    else if (at && (await $.clock.now()) - at > 2 * 60_000) outcome = { ok: false, error: 'asked too long ago' }
    else {
      try {
        const sent = await $.mcp.call('ccd_session_mgmt', 'send_message', { session_id: to, message: relayed(text) })
        const said = sent.content.map(block => (block.type === 'text' ? (block.text ?? '') : '')).join('\n').trim()
        outcome = sent.isError ? { ok: false, error: said.slice(0, 600) } : { ok: true, said: said.slice(0, 600) }
      } catch (err) {
        outcome = { ok: false, error: String(err).slice(0, 600) }
      }
    }
    await $.fs.write(file('relay', `${S.sid}.done.json`), JSON.stringify({ ...outcome, id: data.id, at: await $.clock.now() }))
  } catch (err) {
    $.ui.log(`agent-orbs: a message for a sleeping orb could not be passed on (${String(err)})`)
  } finally {
    S.relaying = false
  }
}

async function removeSessionFile($: Engine): Promise<void> {
  try {
    await $.fs.remove(file('sessions', `${S.sid}.json`))
  } catch {
    // already gone
  }
}

export const register: Register = on => {
  on('session.start', async ($, e, next) => {
    await init($)
    S.app = e.surface === 'terminal' ? '' : 'Claude'
    await resume($)
    $.clock.every(HEARTBEAT_MS, () => void heartbeat($))
    $.clock.every(1000, () => void pollInbox($))
    $.clock.every(1000, () => void pollRequests($))
    $.clock.every(1000, () => void pollRelay($))
    return next(e)
  })

  on('prompt.submit', async ($, e, next) => {
    await init($)
    const text = typeof e.text === 'string' ? e.text : ''
    const byUser = USER_ORIGINS.has(e.origin.kind) && !e.isMeta && !e.command
    const orb = byUser ? parseOrb(text) : undefined
    if (orb?.leave) await leave($)
    else if (orb?.join) await join($, orb.name)
    else if (S.joined && !(await $.fs.exists(file('joined', `${S.sid}.json`)))) await leave($)
    else if (!S.joined) await resume($) // reloaded since the session joined: pick the orb back up
    if (!S.joined) return next(e)
    let prompt = e
    if (e.command && USER_ORIGINS.has(e.origin.kind) && !e.isMeta) {
      S.asked.push({ text: text.trim(), at: await $.clock.now(), any: true })
    }
    if (byUser) {
      S.lastPrompt = text.trim()
      S.promptAt = await $.clock.now()
      S.asked.push({ text: S.lastPrompt, at: S.promptAt })
      if (!orb && typeof e.text === 'string') {
        const notes = await takeNotes($)
        if (notes.length) prompt = { ...e, text: withNotes(notes, e.text) }
      }
    }
    await loadProfile($)
    // The orb instructions travel with the prompt: the system prompt's
    // compose hook can be passed over by a plugin that runs first.
    const { full, reminder } = await instructions($)
    const note = S.instructed ? reminder : full
    S.instructed = true
    return next({ ...prompt, context: [...(e.context ?? []), note] })
  })

  on('session.compact', async ($, e, next) => {
    const compacted = await next(e)
    if (e.agentId === undefined) S.instructed = false // the full text goes again
    return compacted
  })

  on('turn.start', async ($, e, next) => {
    const started = await next(e)
    if (e.agentId === undefined && S.joined) {
      S.working = true
      S.waiting = undefined
      S.turnId = started.turnId
      S.turnPrompt = takeAsked(typeof e.text === 'string' ? e.text : '', await $.clock.now())
      const passed = S.turnPrompt ? undefined : unrelayed(typeof e.text === 'string' ? e.text : '')
      if (passed) { // the user's message, passed on while this thread slept: their prompt
        S.lastPrompt = passed
        S.promptAt = await $.clock.now()
        S.turnPrompt = { text: passed, at: S.promptAt }
      }
      S.quiet = S.turnPrompt === undefined && onlyLoadNotice(typeof e.text === 'string' ? e.text : '')
      S.spokenFresh = false
      S.plan = undefined
      S.action = ''
      await save($)
    }
    return started
  })

  on('turn.complete', async ($, e, next) => {
    const done = await next(e)
    if (e.agentId === undefined && S.joined) {
      S.working = false
      S.waiting = undefined
      // an interrupted turn, or one that failed with nothing said, leaves the last answer as it was;
      // so does a turn that only said the add-ons loaded
      if (e.reason !== 'aborted' && !(e.reason === 'error' && !e.answer) && !S.quiet) {
        S.replyId = e.turnId
        S.replyText = e.answer ?? ''
        S.replyPrompt = S.turnPrompt
      }
      S.turnPrompt = undefined
      S.quiet = false
      S.plan = undefined
      S.action = ''
      S.agents = await agentsAtWork($)
      // A reload mid-turn forgets the turn's id: the spoken version given
      // since the turn began belongs to the turn that ends now.
      if (S.spokenFresh && S.spoken) S.spoken = { ...S.spoken, turnId: e.turnId }
      S.spokenFresh = false
      await save($)
    } else if (e.agentId !== undefined && S.joined && !S.working && S.agents) {
      const left = await agentsAtWork($, e.agentId) // a subagent done after the turn: one fewer at work
      if (left !== S.agents) {
        S.agents = left
        await save($)
      }
    }
    return done
  })

  on('session.state', async ($, e, next) => {
    if (S.joined) {
      const before = S.waiting
      if (S.asking) {
        S.waiting = S.asking // a question dialog says more than the state does
      } else if (e.status === 'waiting') {
        const what = e.waitingFor ?? ''
        const detail = what === 'permission prompt' ? S.lastTool?.detail : undefined
        S.waiting = before ?? { what, since: await $.clock.now(), detail }
      } else {
        S.waiting = undefined
      }
      const agents = S.agents
      if (e.status === 'idle') S.agents = 0 // idle: no agent of its own at work
      if (before !== S.waiting || agents !== S.agents) await save($)
    }
    return next(e)
  })

  // Questions and plans the session puts to the user, while their dialog is
  // open; and every tool about to run, for what a permission prompt is about.
  on('tool.call', async ($, e, next) => {
    if (!S.joined || e.agentId !== undefined) return next(e)
    const tool = String(e.tool)
    const args = e as unknown as Record<string, unknown>
    S.lastTool = { tool, detail: toolDetail(tool, args) }
    if (tool !== 'AskUserQuestion' && tool !== 'ExitPlanMode') {
      const doing = toolDoing(tool, args)
      const changed = readPlan(tool, args) || (doing !== '' && doing !== S.action)
      if (doing) S.action = doing
      if (changed && S.working) await save($)
      return next(e)
    }
    S.asking = describeAsk(tool, args, await $.clock.now())
    S.waiting = S.asking
    await save($)
    try {
      return await next(e)
    } finally {
      S.asking = undefined
      S.waiting = undefined
      await save($)
    }
  })

  on('tool.run', { tool: TOOL_LISTED }, async ($, e) => {
    const args = e as unknown as Record<string, unknown>
    if (args.agentId !== undefined) {
      return { result: 'Only the main conversation speaks through the orb; nothing was sent.' }
    }
    const text = typeof args.text === 'string' ? args.text.trim() : ''
    if (!text) return { result: 'Nothing was sent: the spoken text was empty.' }
    if (typeof args.title === 'string' && args.title.trim()) S.modelTitle = args.title.trim().slice(0, 60)
    // Just reloaded (the engine reloads a mod before its own tool runs):
    // read the joined file now rather than wait for session.start.
    await init($)
    if (!S.joined) await resume($)
    if (!S.joined) return { result: 'This session has no orb right now; nothing was sent.' }
    if (S.quiet) return { result: 'This turn only says the add-ons loaded: the orb stays quiet, nothing was sent.' }
    S.spoken = { turnId: S.turnId ?? 'pending', text: text.slice(0, 1200) }
    S.spokenFresh = true
    await save($)
    return { result: 'Handed to the orb. It plays only when the user clicks it; nothing has been heard yet.' }
  })

  // typed as orb_say, as orb_send below
  on('tool.run', { tool: COMPACT_LISTED as typeof TOOL_LISTED }, async ($, e) => {
    const args = e as unknown as Record<string, unknown>
    if (args.agentId !== undefined) return { result: 'Only the main conversation can compact; nothing was queued.' }
    const focus = typeof args.focus === 'string' ? args.focus.trim().slice(0, 500) : ''
    $.clock.after(50, () => void runCompact($, focus))
    return { result: 'Queued: /compact runs as soon as this answer is finished.' }
  })

  // typed as orb_say: the engine's list of tools knows orb_send only once it has loaded it
  on('tool.run', { tool: SEND_LISTED as typeof TOOL_LISTED }, async ($, e) => {
    const args = e as unknown as Record<string, unknown>
    const field = (key: string) => (typeof args[key] === 'string' ? (args[key] as string).trim() : '')
    const path = field('path')
    if (!path) return { result: "Nothing was sent: give the file's path." }
    await init($)
    if (!S.joined) await resume($)
    if (!S.joined) return { result: 'This session has no orb right now; nothing was sent.' }
    let size = 0
    let modified = 0
    try {
      const info = await $.fs.stat(path)
      if (info.kind !== 'file') return { result: 'Nothing was sent: that is not a file. Send one file, or zip a folder first.' }
      size = info.size
      modified = info.mtimeMs
    } catch {
      return { result: `Nothing was sent: ${path} was not found.` }
    }
    if (size > SEND_MAX_MB * 1024 * 1024) {
      return { result: `Nothing was sent: the file is ${Math.round(size / 1048576)} MB, and the phone takes up to ${SEND_MAX_MB} MB.` }
    }
    const now = await $.clock.now()
    const sent = await alreadySent($, path, size, modified, now)
    if (sent) {
      const at = new Date(sent.at)
      const hhmm = `${String(at.getHours()).padStart(2, '0')}:${String(at.getMinutes()).padStart(2, '0')}`
      return { result: `Already on the phone: ${sent.name}, sent at ${hhmm} and unchanged since. Nothing was sent again.` }
    }
    const id = `${now}-${Math.floor(Math.random() * 0xffffff).toString(16).padStart(6, '0')}`
    const name = (field('name') || folderName(path)).slice(0, 120)
    const ext = (name.match(/\.[A-Za-z0-9]{1,8}$/)?.[0] ?? folderName(path).match(/\.[A-Za-z0-9]{1,8}$/)?.[0] ?? '').toLowerCase()
    const stored = `${id}${ext}`
    try {
      await $.fs.copy(path, file('artifacts', stored))
    } catch (err) {
      return { result: `Nothing was sent: the file could not be copied (${String(err)}).` }
    }
    const caption = field('caption').slice(0, 300)
    const title = S.name || S.modelTitle
    const meta = { id, sid: S.sid, title, name, file: stored, caption, size, at: now, source: path, modified }
    await $.fs.write(file('artifacts', `${id}.json`), JSON.stringify(meta, null, 1)) // last: the app now takes it
    return { result: `Sent to the phone: ${name}. It shows in this orb's chat and the Artifacts list.` }
  })

  on('session.end', async ($, e, next) => {
    if (S.joined && S.sid) await removeSessionFile($)
    return next(e)
  })
}
