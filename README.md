# RepoAI

RepoAI is a Next.js client and a Spring Boot API. Open this folder in IntelliJ IDEA.

## IntelliJ IDEA setup

1. Set the Project SDK to JDK 21 or newer (JDK 26 is installed on this machine).
2. Load the Maven project at `pom.xml` in the project root. The backend module is `backend` (Java 21; JDK 26 also works).
3. Set up the client as an npm project using `client/package.json`.
4. Start PostgreSQL with pgvector from the IntelliJ terminal: `docker compose up -d postgres`.
5. Run `com.repoai.backend.BackendApplication` from the backend module.
6. In a second terminal, run `npm ci` from `client`, then `npm run dev -- --port 3001`.
7. Open `http://localhost:3001`.

The local API uses `http://localhost:8082` and PostgreSQL uses port `5433`. Local
database and encryption defaults are provided for development. The client uses
`http://localhost:8082` for its API by default. If port 8082 is occupied, choose
another backend port and set `NEXT_PUBLIC_API_BASE_URL` to match before starting Next.js.
Set `GOOGLE_API_KEY`
and `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET` to enable Gemini AI responses and GitHub
sign-in. Create a Gemini Developer API key in [Google AI Studio](https://aistudio.google.com/apikey),
then add `GOOGLE_API_KEY=your-key` as an environment variable in IntelliJ IDEA's Run Configuration
for `BackendApplication` (or put it in the ignored local `backend/src/main/resources/application.properties`
file). Do not paste the key into chat or commit it. Gemini API billing and free-tier limits are separate
from a Gemini app subscription. Register the GitHub OAuth callback URL on the port used by the backend:
`http://localhost:8082/login/oauth2/code/github`.

The backend's `application.properties` is intentionally ignored by Git in this
workspace. Keep real credentials in environment variables or that local file; do
not commit secrets.
