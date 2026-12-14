const fs = require("node:fs");
const path = require("node:path");

function normalizedIdentity(test) {
  const file = path.relative(process.cwd(), test.location.file).split(path.sep).join("/");
  const parts = test.titlePath().filter(Boolean);
  while (parts.length && (parts[0] === test.parent.project()?.name || parts[0] === file || parts[0] === path.basename(file))) {
    parts.shift();
  }
  return `${file}::${parts.join(" > ")}`;
}

class EvidenceReporter {
  constructor() {
    this.tests = [];
    this.config = null;
  }

  onBegin(config) {
    const project = config.projects.find((value) => value.name === "chromium") || config.projects[0];
    this.config = {
      workers: config.workers,
      project: project?.name,
      repeatEach: project?.repeatEach,
      retries: project?.retries,
    };
  }

  onTestEnd(test, result) {
    this.tests.push({
      identity: normalizedIdentity(test),
      project: test.parent.project()?.name,
      outcome: result.status,
      expectedStatus: test.expectedStatus,
      retry: result.retry,
      repeatEachIndex: test.repeatEachIndex,
    });
  }

  async onEnd(result) {
    const output = process.env.PLAYWRIGHT_EVIDENCE_OUTPUT_FILE;
    if (!output) throw new Error("PLAYWRIGHT_EVIDENCE_OUTPUT_FILE is required");
    fs.writeFileSync(output, JSON.stringify({
      schemaVersion: 1,
      status: result.status,
      config: this.config,
      tests: this.tests,
    }, null, 2));
  }
}

module.exports = EvidenceReporter;
