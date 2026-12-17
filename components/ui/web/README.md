# SciServer Web

The new SciServer web interface: a [Next.js](https://nextjs.org/) 16 app
(Pages Router) using React 18, MUI 5 rendered through styled-components, and
Apollo Client. It gets all its data from the GraphQL service in `../graphql`;
it never calls the legacy backends directly (the one planned exception is
file upload/download, which goes straight to the files service).

> Next.js 16 differs from older versions. Before using an API you remember
> from earlier releases, check the bundled docs in `node_modules/next/dist/docs/`.

## Running it locally

Requirements: Node 22 and Yarn 1.

```bash
yarn install
yarn dev
```

Open [http://localhost:3000](http://localhost:3000). Start the GraphQL
service as well (see `../graphql/README.md`), or point
`NEXT_PUBLIC_GRAPHQL_URL` at one that is already running.

| Command      | What it does                                       |
| ------------ | -------------------------------------------------- |
| `yarn dev`   | Dev server with hot reload                         |
| `yarn build` | Production build (`output: 'standalone'`)          |
| `yarn start` | Serve the production build                         |
| `yarn lint`  | ESLint over `.ts` and `.tsx` files                 |

### Environment

Settings live in `.env.development` (used by `yarn dev`). Every variable is
`NEXT_PUBLIC_*`, which means Next.js **inlines it into the bundle at build
time**. After changing one, restart `yarn dev`; in a deployment the value is
baked in when the image builds, so a running pod keeps the old value until it
is recreated.

The ones you will touch most:

- `NEXT_PUBLIC_GRAPHQL_URL`: the GraphQL endpoint, usually
  `http://localhost:4000/graphql` locally.
- `NEXT_PUBLIC_BASE_PATH`: the path prefix the app is served under (it feeds
  `basePath` in `next.config.js`).
- `NEXT_PUBLIC_FILE_SERVICE_URL`, `NEXT_PUBLIC_DASHBOARD_URL`,
  `NEXT_PUBLIC_LOGIN_PORTAL_URL`, `NEXT_PUBLIC_NOTEBOOKS_URL`: other
  SciServer services the UI links to.
- `NEXT_PUBLIC_*_DEFAULT`, `NEXT_PUBLIC_QUICK_START_CONFIG`,
  `NEXT_PUBLIC_COMPUTE_*`: defaults for compute sessions and jobs.

Keep local-only tweaks out of commits.

## How the code is laid out

| Path                    | Contents                                                          |
| ----------------------- | ----------------------------------------------------------------- |
| `pages/`                | Routes. One file per route (`pages/jobs/index.tsx` is `/jobs`). Pages stay thin: set the `<Head>`, wrap in `Layout`, render a component |
| `components/content/`   | The actual screens, grouped by feature (compute, datasets, jobs, landing, login, newComputeSession) |
| `components/common/`    | Shared pieces: layout, drawer, toolbar                             |
| `components/wrappers/`  | Provider and wrapper components                                    |
| `context/`              | React contexts (user, app state)                                   |
| `src/graphql/`          | The GraphQL documents (`gql` queries and mutations) per feature, plus the generated types |
| `src/config/`, `src/utils/`, `src/services/` | Static config, helpers, and service code |
| `apollo-client.ts`      | Apollo client: the auth link sends the token cookie as the `authorization` header |

## Making changes

### Adding a page

1. Create the screen component in `components/content/<feature>/`.
2. Create `pages/<route>.tsx` that renders it inside `Layout`. Copy
   `pages/datasets/index.tsx` as a starting point.
3. Add a menu entry in `components/common/drawer.tsx` if it needs one.

### Calling a new GraphQL endpoint

1. Add the endpoint in `../graphql` first (see its README).
2. Write the query or mutation in `src/graphql/<feature>.ts` with `gql`, and
   use it with `useQuery` / `useLazyQuery` / `useMutation`.
3. Sync the types (below).

### Keeping GraphQL types in sync

`src/graphql/typings.ts` is a **hand-synced copy** of
`../graphql/src/generated/typings.ts`; codegen does not update it. After any
schema change, run `yarn generate` in `../graphql`, copy the generated file
over `src/graphql/typings.ts`, and keep this file's own `Context` type at the
top (it is the only part that differs). A quick check:
`git diff src/graphql/typings.ts` should show only your schema changes.

## Testing

There is no automated test runner on `main` yet (Vitest and Playwright for
the web app are planned with the Files screen). Until then, before opening a
pull request run:

```bash
yarn lint
yarn tsc --noEmit
yarn build
```

Then check the change by hand in `yarn dev`:

- Exercise the screens you touched, including the empty, loading and error
  states (stop the GraphQL service to see the error path).
- Watch the browser console and the network tab: no failed GraphQL requests
  and no React warnings.
- Resize the window and check the layout holds on a narrow width.
- If you changed an `.env` value, restart the dev server first.
