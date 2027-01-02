// Local development proxy. The frontend owns the OIDC session and bearer header.
import { readFileSync } from "node:fs";
import { Agent } from "node:https";
import { resolve } from "node:path";
import { createServer } from "../../../gh-app/node_modules/vite/dist/node/index.js";

const root = resolve("../gh-app");
const target = "https://127.0.0.1:8444";
const agent = new Agent({ ca: readFileSync("target/kcdev/tls.crt") });
const proxy = { target, agent, secure: true, changeOrigin: true };
const server = await createServer({
  root,
  configLoader: "runner",
  cacheDir: resolve("target/live-vite"),
  server: {
    host: "127.0.0.1",
    port: 5173,
    strictPort: true,
    proxy: { "/api/v1": proxy, "/fhir": proxy },
  },
});
await server.listen();
server.printUrls();
