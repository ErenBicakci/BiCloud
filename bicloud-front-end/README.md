# BiCloud dashboard

React 19 + Vite single-page app for the BiCloud control plane. See the
[main README](../README.md) for the whole system.

```bash
npm install
npm run dev      # http://localhost:5173, proxies /api-cp to the control plane on :8080
npm run lint
npm run build    # static files in dist/
```

| Path | Contents |
| --- | --- |
| `src/pages` | One folder per area: dashboard, projects, workers, audit, admin, auth |
| `src/components` | Layout and shared UI (modals, log viewer, topology map, command palette) |
| `src/services` | API clients on top of one Axios instance (`http.js`) that adds the JWT |
| `src/context` | Auth, theme and toast providers |

`Dockerfile` builds the app and serves it with nginx, which replaces the Vite
proxy: it forwards `/api-cp` to a host named `bicloud-control-plane`.
