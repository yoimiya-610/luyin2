import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";

const root = fileURLToPath(new URL(".", import.meta.url));
const files = {
  "/": ["index.html", "text/html"],
  "/index.html": ["index.html", "text/html"],
  "/styles.css": ["styles.css", "text/css"],
  "/app.js": ["app.js", "text/javascript"],
  "/storage.js": ["storage.js", "text/javascript"],
  "/graphs.js": ["graphs.js", "text/javascript"],
  "/demo.js": ["demo.js", "text/javascript"],
};
const port = Number(process.argv[2] || 8765);
const server = createServer(async (request, response) => {
  const route = Object.hasOwn(files, request.url?.split("?")[0]) ? files[request.url.split("?")[0]] : null;
  if (!route || !["GET", "HEAD"].includes(request.method)) {
    response.writeHead(404).end();
    return;
  }
  try {
    const data = await readFile(resolve(root, route[0]));
    response.writeHead(200, {
      "Content-Type": route[1] + "; charset=utf-8",
      "Content-Length": data.length,
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
    }).end(request.method === "HEAD" ? undefined : data);
  } catch {
    response.writeHead(500).end();
  }
});
server.listen(port, "127.0.0.1", () => console.log(`http://localhost:${port}/`));
