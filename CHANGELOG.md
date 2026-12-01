# Changelog

Releases on GitHub take their notes from the section of their version here.
After hosting in the jenkinsci organization, notes are drafted from pull request labels on GitHub Releases.

## 1.0.1

- sqlite-jdbc 3.54.1.0 (was 3.49.1.0).
- Jenkins plugin parent POM 6.2250.va_d01d559a_209.
- GitHub Actions: checkout v7, setup-java v6, upload-artifact v7.
- MIT `LICENSE` file added to the repository.

## 1.0.0

First release.

- **Store**: every finished run of the tracked jobs, with its Pipeline stages, in a local SQLite file
  (`$JENKINS_HOME/ci-stability/stats.db`); the history outlives the build discarder. *Recalculate from Jenkins*
  re-reads the runs Jenkins still keeps; *Export / Import database* move the store between instances.
- **Dashboard** `/ci-stability/`: views of multibranch projects or plain jobs (regex, row labels), lanes
  (Main, Release, PR, Dev — configurable), KPI tiles (last 7 days vs the 7 before), charts and tables of runs,
  success rate, durations (mean, median, p90) and flakiness. Period toggle: the last 30 days or 26 weeks.
- **Job page**: per lane run and stage trends, branches, and a stage grid of every stored run.
- **Delivery flows**: lead time across jobs (e.g. merged → verified → published), linking runs by upstream
  cause, a URL in a parameter, or a URL in a commit message; wait vs run time per step; chain status
  (delivered, failed, in progress, stopped).
- **Alerts**: red streak, success rate, duration regression and flakiness, with warning and critical
  thresholds per view and lane; a message to Mattermost only when the state changes, and on recovery.
  Credentials: username/password, token, or incoming webhook.
- **Prometheus** `/ci-stability/metrics`: run counters, success ratio, duration quantiles, stage metrics,
  alerts and flow lead times; only the jobs the scraping user can read.
- **Configuration**: Manage Jenkins → System, Configuration as Code (`unclassified: ciStability:`), and
  YAML export/import from the dashboard when the configuration-as-code plugin is installed.
