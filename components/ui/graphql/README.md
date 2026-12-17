# SciServer GraphQL

The GraphQL middleware between the Next.js web app (`../web`) and SciServer's
legacy backend services (files service, compute, RACM, login portal). It is an
[Apollo Server 4](https://www.apollographql.com/docs/apollo-server/) app on
Express. It holds no data of its own: every resolver forwards the caller's
token to a backend REST API and reshapes the response.

New to GraphQL? [Start here](https://graphql.org/learn/).

## Running it locally

Requirements: Node 22 and Yarn 1.

```bash
yarn install
yarn dev
```

`yarn dev` regenerates the types, builds with webpack in watch mode and
restarts the server (via nodemon) on every change. The server listens on
[http://localhost:4000/graphql](http://localhost:4000/graphql), and
`GET /healthz` returns `Okay!`.

### Environment

The backend URLs come from a `.env` file in this folder (loaded by `dotenv`,
see `src/environment.ts`). Ask a teammate for the values of your target
environment, and keep your local `.env` out of commits.

| Variable                | Backend                                   |
| ----------------------- | ----------------------------------------- |
| `FILES_BASE_URL`        | Files service                             |
| `COMPUTE_BASE_URL`      | Compute / container API                   |
| `RACM_BASE_URL`         | RACM (jobs at `jobm/rest/`, users at `ugm/rest/`) |
| `LOGIN_PORTAL_BASE_URL` | Login portal                              |
| `IDIES_ENV`             | `prod` turns off introspection and the playground |

CORS allows `http://localhost:3000` (the web app) and `http://localhost:4001`;
add origins in `src/environment.ts`.

### Trying a query by hand

Open the URL above in a browser to get Apollo's sandbox. Every request needs
your SciServer token in the `Authorization` header (copy it from the
SciServer dashboard or from the `ACCESS_TOKEN_KEY` cookie in the web app). In
the sandbox, add it under **Headers**:

```
authorization: <your token>
```

## How the code is laid out

Each feature (accounts, containers, datasets, domains, jobs, volumes) has up
to three files that share a name:

| Folder           | Role                                                                 |
| ---------------- | -------------------------------------------------------------------- |
| `src/types/`     | The schema (SDL) for the feature: types, queries, mutations          |
| `src/resolvers/` | Thin functions that call the data source from the request context    |
| `src/data/`      | A `RESTDataSource` class that talks to the legacy backend            |
| `src/utils/`     | Shared helpers                                                       |
| `src/generated/` | Output of `yarn generate` (`typings.ts`, `schema.graphql`). Do not edit |

`src/main.ts` builds one data-source instance per request, all sharing the
caller's token, and puts them in the GraphQL context. `src/types/root.ts` and
`src/resolvers/root.ts` stitch the per-feature pieces together.

## Making changes

### Adding or changing an endpoint

1. **Schema:** add the type, query or mutation to the feature's file in
   `src/types/`. A brand-new feature file also has to be added to the list in
   `src/types/root.ts`.
2. **Types:** run `yarn generate`. This updates `src/generated/typings.ts`,
   which gives you typed resolvers (`QueryResolvers`, `MutationResolvers`).
   `yarn dev` and `yarn build` do this automatically, but run it by hand if
   your editor complains about missing types.
3. **Data source:** add a method to the feature's class in `src/data/` that
   calls the backend and maps the response to the generated type. Keep the
   backend untouched wherever possible; adapt in this layer instead.
4. **Resolver:** add the resolver in `src/resolvers/` and, for a new feature
   file, spread it into `Query` / `Mutation` in `src/resolvers/root.ts`.
5. **Web app:** if the web app will use it, add the query in
   `../web/src/graphql/` and copy the new types across (see the web README,
   "Keeping GraphQL types in sync").

### Style

ESLint (airbnb + prettier) runs with:

```bash
yarn eslint src --ext .ts
```

Whole-file `eslint-disable` comments at the top of a file are allowed.

## Testing

There is no automated test runner on `main` yet. A Vitest setup for this
package is on the `graphql-vitest-setup` branch and will land with its pull
request; until then, check a change like this:

1. `yarn eslint src --ext .ts`
2. `yarn tsc --noEmit`
3. `yarn build` (the same build the Docker image does)
4. `yarn dev` and run the new or changed query against a real backend in the
   sandbox, then try it with a bad token and a bad argument too. For
   mutations, use a throwaway volume or container.
