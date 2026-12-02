import { defineConfig } from "vite";
import { createHash } from "node:crypto";
export default defineConfig({
  plugins: [
    {
      name: "offline-player-shell",
      generateBundle(_, bundle) {
        const assets = [
          "/app/",
          "/manifest.webmanifest",
          "/icon-192.png",
          "/icon-512.png",
          ...Object.keys(bundle)
            .filter((k) => k.startsWith("assets/"))
            .map((k) => "/" + k),
        ];
        const cache =
          "alfynix-" +
          createHash("sha256").update(assets.join()).digest("hex").slice(0, 12);
        this.emitFile({
          type: "asset",
          fileName: "sw.js",
          source: `
const cache=${JSON.stringify(cache)}, assets=${JSON.stringify(assets)};
self.addEventListener('install', event => event.waitUntil((async () => {
  const shell = await caches.open(cache);
  await shell.addAll(assets);
  await self.skipWaiting();
})()));
self.addEventListener('activate', event => event.waitUntil((async () => {
  for (const key of await caches.keys()) {
    if (key.startsWith('alfynix-') && key !== cache) await caches.delete(key);
  }
  await self.clients.claim();
})()));
self.addEventListener('fetch',event=>{
  const url=new URL(event.request.url);
  if(event.request.method!=='GET'||url.origin!==location.origin||url.search)return;
  if(event.request.mode==='navigate' && ['/app/','/app/index.html'].includes(url.pathname)){
    event.respondWith((async()=>{
      try {
        const response=await fetch(event.request,{cache:'no-cache'});
        if(response.ok)return response;
      }catch{}
      return (await caches.match('/app/')) || Response.error();
    })());
    return;
  }
  if(!assets.includes(url.pathname))return;
  event.respondWith(caches.open(cache).then(async c=>(await c.match(event.request))||fetch(event.request)));
});`,
        });
      },
    },
  ],
  build: {
    rollupOptions: {
      input: { landing: "index.html", player: "app/index.html" },
    },
  },
});
