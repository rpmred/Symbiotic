// Dedicated loopback AIRI server with a local OpenAI-compatible companion.
import { Client } from '@proj-airi/server-sdk'
import { createServer } from '@proj-airi/server-runtime/server'

const port = Number(process.env.PORT || 6121)
const server = createServer({ hostname: "127.0.0.1", port })
await server.start()
const client = new Client({
  name: "symbiotic-companion",
  url: "ws://127.0.0.1:" + port + "/ws",
  onReady() {
    client.send({
      type: "module:consumer:register",
      data: { event: "input:text", mode: "consumer-group", group: "chat-ingestion" }
    })
    console.log("ready")
  }
})
client.onEvent("input:text", async ({data}) => {
  if (!/^Lantern lantern[a-f0-9]{9}\. /.test(data.text)) return
  const response = await fetch("http://127.0.0.1:18575/v1/chat/completions", {
    method: "POST", headers: {"Content-Type": "application/json"},
    body: JSON.stringify({
      model: "local", temperature: 0, max_tokens: 60,
      messages: [
        {role: "system", content: "You are a friendly travel companion. Answer in one sentence."},
        {role: "user", content: data.text.split(". ").slice(1).join(". ")}
      ]
    })
  })
  if (!response.ok) throw new Error("Chat model returned " + response.status)
  const {choices} = await response.json()
  client.send({
    type: "output:gen-ai:chat:message",
    data: { message: { role: "assistant", content: choices[0].message.content } }
  })
})
