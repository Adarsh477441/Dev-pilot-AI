# DevPilot

**Chat with your codebase.** Sign in with GitHub, pick a repository, let DevPilot index it, then ask questions in plain English and get answers grounded in your code, with clickable file citations.

DevPilot uses **RAG (retrieval-augmented generation)**: your repo is split into chunks, each chunk is turned into an embedding vector and stored in Postgres (pgvector). When you ask a question, the most similar chunks are retrieved and sent to the LLM together with your question.

---

## Screenshots

### Dashboard
![Dashboard](docs/screenshots/dashboard.png)

### Indexing progress
![Indexing](docs/screenshots/indexing.png)

### Chat with file citations
![Chat with citations](docs/screenshots/chat.png)

---

## How it works

```
Browser (Next.js, :3000)
   |  GitHub OAuth login, REST calls, SSE stream for chat
   v
Spring Boot API (:8080)
   |-- Auth ------------> GitHub OAuth2 (access token stored encrypted per user)
   |-- Indexing --------> GitHub API --> filter --> chunk --> embeddings API --> pgvector
   |-- Chat ------------> embed question --> top-8 similar chunks --> LLM --> streamed reply
   v
PostgreSQL 16 + pgvector (Docker, host port 5433)
```

**Indexing pipeline**

1. Read the repo file tree from GitHub.
2. Filter: skip `node_modules`, build output, lock files, minified/generated files, images and oversized files. README and source code are indexed first, tests last.
3. Download files in parallel and split them into chunks (about 2,000 characters each, every chunk prefixed with its file path).
4. Embed the chunks in small batches, throttled to the provider's per-minute quota, and store them in `vector_store`.
5. Progress (`files processed / total`, `chunks embedded`) is polled by the UI; chat unlocks when the status is `READY`.

**Chat pipeline:** validate session, save the user message, retrieve the top 8 chunks for the repo, build the prompt, stream the model's reply over Server-Sent Events, save the reply with its citations.

---

## Tech stack

| Layer | Technology |
|-------|------------|
| Frontend | Next.js 16, React 19, TanStack Query |
| Backend | Java 21, Spring Boot 4.1, Spring Security (OAuth2 login), Spring Data JPA |
| AI | Spring AI 2.0. Default setup: Gemini chat `gemini-3.5-flash-lite` through its OpenAI-compatible endpoint, and Gemini embeddings `gemini-embedding-001` (1536 dimensions) through the native Google GenAI module |
| Database | PostgreSQL 16 with pgvector (`pgvector/pgvector:pg16`) |

---

## Quick start (local)

### Prerequisites

- Java **21** (`java -version` must say 21; Java 17 fails with `UnsupportedClassVersionError`)
- Node.js 20+ and npm
- Docker Desktop (running)
- A GitHub account, and a Gemini API key (free at <https://aistudio.google.com/apikey>)

### 0. Clone the repo

```bash
git clone https://github.com/Adarsh477441/Dev-pilot-AI.git
cd Dev-pilot-AI
```

### 1. Create a GitHub OAuth app

GitHub > Settings > Developer settings > OAuth Apps > New OAuth App

| Field | Value |
|-------|-------|
| Homepage URL | `http://localhost:3000` |
| Authorization callback URL | `http://localhost:8080/login/oauth2/code/github` |

Copy the **Client ID** and generate a **Client secret**.

### 2. Configure the backend

```bash
cd backend/src/main/resources
cp application.properties.example application.properties
```

Then either paste your keys into `application.properties` (the file is git-ignored) **or** set environment variables, which is the safer option:

```powershell
# Windows PowerShell
$env:GEMINI_API_KEY       = "your-gemini-key"
$env:GITHUB_CLIENT_ID     = "your-github-client-id"
$env:GITHUB_CLIENT_SECRET = "your-github-client-secret"
```

```bash
# macOS / Linux
export GEMINI_API_KEY=... GITHUB_CLIENT_ID=... GITHUB_CLIENT_SECRET=...
```

If a `${...}` value is left unset, GitHub shows a **404** on login and the AI calls fail with 401. Setting the variables fixes both.

### 3. Start everything

```bash
# from the project root: database
docker compose up -d

# backend (new terminal)
cd backend
./mvnw spring-boot:run          # Windows: .\mvnw spring-boot:run

# client (new terminal)
cd client
npm install
npm run dev
```

Open <http://localhost:3000>, click **Continue with GitHub**, pick a repository and index it.

---

## Configuration reference

All settings live in `backend/src/main/resources/application.properties`.

| Property | Default | Meaning |
|----------|---------|---------|
| `spring.ai.openai.api-key` | `${GEMINI_API_KEY}` | Gemini key (chat; embeddings reuse it) |
| `spring.ai.openai.chat.options.model` | `gemini-3.5-flash-lite` | Chat model used to answer questions |
| `spring.ai.google.genai.embedding.text.model` / `.dimensions` | `gemini-embedding-001` / `1536` | Embedding model. Dimensions must match `spring.ai.vectorstore.pgvector.dimensions` |
| `spring.security.oauth2.client.registration.github.client-id` / `client-secret` | `${GITHUB_CLIENT_ID}` / `${GITHUB_CLIENT_SECRET}` | GitHub OAuth app |
| `app.frontend-url`, `app.cors.allowed-origins` | `http://localhost:3000` | Where the UI runs |
| `app.token-encryptor-password`, `app.token-encryptor-salt` | placeholders | Encrypt GitHub tokens in the database. **Change both for any real deployment** (salt must be a hex string) |
| `app.indexing.embeddings-per-minute` | `80` | Throttle for the embeddings API. `0` = unlimited (paid tier) |
| `app.indexing.embed-batch-size` | `10` | Chunks per embeddings request |
| `app.indexing.chunk-size` | `2000` | Approximate characters per chunk (bigger = fewer API calls) |
| `app.indexing.max-file-bytes` | `51200` | Skip files larger than this |
| `app.indexing.max-files` | `300` | Max files indexed per repo (most relevant first) |
| `app.indexing.fetch-concurrency` | `4` | Parallel GitHub downloads |
| `app.github.api-delay-ms` | `150` | Pause before each GitHub request (stays under GitHub's secondary rate limit) |

The client reads `NEXT_PUBLIC_API_BASE_URL` (default `http://localhost:8080`).

---

## Indexing speed

Downloading files from GitHub takes seconds. **The slow part is embedding**, because free embedding tiers allow only about 100 embedded chunks per minute. DevPilot therefore:

- skips files that rarely help (dependencies, build output, lock files, minified, generated, large data files),
- uses larger chunks so there are fewer embedding calls,
- downloads files in parallel while embedding runs,
- throttles embedding requests to stay under the quota, and waits and retries when the provider answers HTTP 429, instead of failing the whole job,
- marks a repo as failed (with a Retry button) if the server restarts mid-index.

Rough expectation on the free tier: about 100 chunks per minute, so a small project (50 to 100 files) takes a minute or two and a large one several minutes. On a paid tier set `app.indexing.embeddings-per-minute=0` to index as fast as the API allows.

**Changing the embedding model?** Vectors from different models are not comparable. Clear the old ones and re-index:

```bash
docker compose exec postgres psql -U postgres -d devpilot -c "TRUNCATE vector_store;"
```

---

## API overview

| Method | Path | Purpose |
|--------|------|---------|
| GET | `/api/auth/login-url` | OAuth entry point |
| GET | `/api/auth/me` | Current user |
| POST | `/api/auth/logout` | Log out |
| GET | `/api/repos?refresh=true` | List (and sync) the user's GitHub repos |
| GET | `/api/repos/{id}` | One repo |
| POST | `/api/repos/{id}/index` | Start indexing (async, returns 202) |
| GET | `/api/repos/{id}/status` | Indexing progress |
| POST / GET | `/api/chat/sessions` | Create / list chat sessions for a repo |
| GET | `/api/chat/sessions/{id}` | Messages of a session |
| POST | `/api/chat/sessions/{id}/messages` | Ask a question (streams the answer as SSE) |

---

## Project structure

```
Dev-pilot-AI/
|-- docker-compose.yml          Postgres + pgvector
|-- docker/postgres/            extension init script
|-- docs/screenshots/           README images
|-- backend/                    Spring Boot API
|   `-- src/main/java/devPilot/backend/
|       |-- config/             security, CORS, async executor, token encryption
|       |-- controllers/        Auth, Repo, Chat endpoints
|       |-- entity/ repository/ JPA models and repositories
|       |-- security/           GitHub OAuth2 user service
|       `-- services/
|           |-- github/         GitHub API client and request pacing
|           |-- indexing/       file filter, chunker, embedding throttle, IndexingService
|           `-- ai/             retrieval, prompt builder, streaming, citations
`-- client/                     Next.js app (login, dashboard, chat UI)
```

---

## Troubleshooting

| Symptom | Cause and fix |
|---------|---------------|
| `UnsupportedClassVersionError ... class file version 65.0` | You are running Java 17. Install JDK 21 and point `JAVA_HOME` at it. |
| GitHub 404 page after "Continue with GitHub", URL contains `client_id=$%7B...` | `GITHUB_CLIENT_ID` is not set. Set the variables and restart the backend. |
| Indexing fails with `429 ... quota` | Free-tier embedding limit. The throttle normally prevents this; lower `app.indexing.embeddings-per-minute`, or wait a minute and retry. |
| `Connection refused` on port 5433 | Run `docker compose up -d` and check Docker Desktop is running. |
| Indexing fails with ``` `index` is not set ``` | Gemini's OpenAI-compatible embeddings endpoint leaves out fields Spring AI requires. Embeddings use the native `spring-ai-starter-model-google-genai-embedding` module instead (already configured). |
| Indexing stuck on "Indexing" after a restart | Fixed automatically on startup (marked failed, click Retry). |

---

## Security notes

- `application.properties` is git-ignored. Keep real keys there only on your machine, or use environment variables / a `.env` file (also git-ignored).
- If a key ever reaches a public repo, chat or screenshot, rotate it.
- GitHub access tokens are stored encrypted. Set strong `app.token-encryptor-*` values before deploying.
- For production create a **separate** GitHub OAuth app whose callback is `https://<your-backend>/login/oauth2/code/github`, and set `app.frontend-url` / `app.cors.allowed-origins` to your deployed frontend URL.
