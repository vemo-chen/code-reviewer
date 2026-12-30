# Local Development

## Requirements

- JDK 1.8
- Maven 3.9+
- MySQL 5.7+ or 8.x
- Node.js 18+

## Backend

Use an isolated database. The default platform runs the original V1 workflow without shadow tables. To compare V2 on opted-in projects, see [shadow review](shadow-review.md). Only one platform should run against a shared database.

For local API or UI work without consuming tasks, use the following arguments. The platform still runs scheduled reports, so keep outbound integrations disabled in development.

```powershell
mvn spring-boot:run "-Dspring-boot.run.arguments=--code-reviewer.app.instance-role=PLATFORM --code-reviewer.app.review-worker.enabled=false"
```

To run the default role from the repository root, use

```powershell
mvn spring-boot:run
```

The backend reads infrastructure settings such as database connection values from `application.yml`, environment variables, or a local ignored config file.

Project-specific credentials are configured in the web console:

- Project creation requires the GitLab project URL and a personal access token. Set `GITLAB_WEBHOOK_URL` to the complete callback URL for this environment, ending in `/api/webhooks/gitlab`. Use a test GitLab instance for development. Only the first project in a repository configures a webhook. Adding another project, including to a legacy repository, reuses the existing webhook without calling the hooks API. Testing a connection does not change webhooks.
- AI review requires selecting a model from the model configuration page.
- WeCom notification requires a project-level webhook URL when the notification switch is enabled.

## Frontend

```powershell
cd web-ui
npm install
npm run dev
```

## Configuration Notes

Do not commit real credentials. Keep local secrets in ignored files such as:

- `src/main/resources/application-local.yml`
- environment variables
- deployment platform secrets
- CI/CD secret stores

The repository only keeps safe example configuration.
