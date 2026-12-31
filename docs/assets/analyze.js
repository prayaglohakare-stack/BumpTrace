/* ==========================================================================
   BumpTrace — Analyze Your Project Client (Real Local HTTP API, Zero Deps)
   ========================================================================== */
(function () {
  'use strict';

  var STORAGE_KEY_JOB = 'bumptrace_active_job_id';
  var STORAGE_KEY_API = 'bumptrace_api_base';
  var SESSION_KEY_TOKEN = 'bumptrace_api_token';
  var TOKEN_HEADER = 'X-BumpTrace-Token';
  var MAX_ZIP_BYTES = 50 * 1024 * 1024;
  var TERMINAL_STATES = { SUCCEEDED: true, FAILED: true, ENVIRONMENT_ERROR: true };

  var sourceMode = 'github';
  var activeJobId = null;
  var activeJobData = null;
  var pollTimer = null;
  var backendHealthy = false;
  var dockerAccessible = false;
  var isSubmitting = false;

  // Elements
  var apiBaseInput = document.getElementById('api-base-input');
  var apiTokenInput = document.getElementById('api-token-input');
  var tokenApplyBtn = document.getElementById('token-apply-btn');
  var tokenClearBtn = document.getElementById('token-clear-btn');
  var healthDot = document.getElementById('health-dot');
  var healthTitle = document.getElementById('health-title');
  var healthMeta = document.getElementById('health-meta');
  var offlineHelp = document.getElementById('offline-help');
  var dockerHint = document.getElementById('docker-hint');
  var form = document.getElementById('analyze-form');
  var tabGithub = document.getElementById('tab-github');
  var tabZip = document.getElementById('tab-zip');
  var panelGithub = document.getElementById('panel-github');
  var panelZip = document.getElementById('panel-zip');
  var feedback = document.getElementById('validation-feedback');
  var validateBtn = document.getElementById('validate-btn');
  var submitBtn = document.getElementById('submit-btn');
  var preZipInput = document.getElementById('pre-zip');
  var brkZipInput = document.getElementById('breaking-zip');
  var preZipInfo = document.getElementById('pre-zip-info');
  var brkZipInfo = document.getElementById('breaking-zip-info');
  var statusBadge = document.getElementById('job-status-badge');
  var stageMsg = document.getElementById('job-stage-msg');
  var metaBlock = document.getElementById('job-meta-block');
  var jobIdText = document.getElementById('job-id-text');
  var verdictRow = document.getElementById('job-verdict-row');
  var verdictText = document.getElementById('job-verdict-text');
  var errorRow = document.getElementById('job-error-row');
  var actionsRow = document.getElementById('job-actions');
  var openHtmlBtn = document.getElementById('open-html-btn');
  var openJsonBtn = document.getElementById('open-json-btn');
  var downloadJsonBtn = document.getElementById('download-json-btn');
  var logOutput = document.getElementById('job-log-output');
  var logUpdated = document.getElementById('log-updated');
  var jobsBody = document.getElementById('jobs-table-body');

  function defaultApiBase() {
    if (window.location.hostname === '127.0.0.1' || window.location.hostname === 'localhost') {
      return window.location.origin;
    }
    var saved = localStorage.getItem(STORAGE_KEY_API);
    return (saved && /^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/.test(saved)) ? saved : 'http://127.0.0.1:8090';
  }

  function getApiBase() {
    return (apiBaseInput.value || '').trim().replace(/\/+$/, '');
  }

  function apiUrl(path) {
    return getApiBase() + path;
  }

  function getApiToken() {
    var val = (apiTokenInput ? apiTokenInput.value : '') || sessionStorage.getItem(SESSION_KEY_TOKEN) || '';
    return val.trim();
  }

  function saveApiToken(tok) {
    var clean = (tok || '').trim();
    if (clean) {
      sessionStorage.setItem(SESSION_KEY_TOKEN, clean);
    } else {
      sessionStorage.removeItem(SESSION_KEY_TOKEN);
    }
  }

  function authHeaders(extra) {
    var h = Object.assign({}, extra || {});
    var tok = getApiToken();
    if (tok) {
      h[TOKEN_HEADER] = tok;
    }
    return h;
  }

  function requireTokenFeedback() {
    showFeedback('err', 'Local API token required or rejected (HTTP 401).', [
      'Paste the API token printed once by `bumptrace server` into the Local API token field above and click Use token.',
      'The token is kept only in sessionStorage for this tab and sent via the X-BumpTrace-Token header (never in URLs).'
    ]);
  }

  function esc(str) {
    var d = document.createElement('div');
    d.textContent = str == null ? '' : String(str);
    return d.innerHTML;
  }

  function formatBytes(bytes) {
    if (bytes < 1024) return bytes + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KiB';
    return (bytes / (1024 * 1024)).toFixed(2) + ' MiB';
  }

  function setMode(mode) {
    sourceMode = mode;
    var isGit = mode === 'github';
    tabGithub.classList.toggle('is-active', isGit);
    tabGithub.setAttribute('aria-selected', isGit ? 'true' : 'false');
    panelGithub.hidden = !isGit;
    tabZip.classList.toggle('is-active', !isGit);
    tabZip.setAttribute('aria-selected', !isGit ? 'true' : 'false');
    panelZip.hidden = isGit;
    clearFeedback();
  }

  tabGithub.addEventListener('click', function () { setMode('github'); });
  tabZip.addEventListener('click', function () { setMode('zip'); });

  function bindZipPreview(input, infoEl, zoneId) {
    var zone = document.getElementById(zoneId);
    input.addEventListener('change', function () {
      var f = input.files && input.files[0];
      if (!f) {
        zone.classList.remove('has-file');
        infoEl.textContent = 'Max 50 MiB compressed — must contain pom.xml.';
        return;
      }
      zone.classList.add('has-file');
      var warn = '';
      if (!f.name.toLowerCase().endsWith('.zip')) warn = ' (warning: expected .zip extension)';
      else if (f.size > MAX_ZIP_BYTES) warn = ' (ERROR: exceeds 50 MiB cap)';
      infoEl.textContent = f.name + ' (' + formatBytes(f.size) + ')' + warn;
    });
  }
  bindZipPreview(preZipInput, preZipInfo, 'pre-dropzone');
  bindZipPreview(brkZipInput, brkZipInfo, 'breaking-dropzone');

  function clearFeedback() {
    feedback.hidden = true;
    feedback.className = 'feedback-box';
    feedback.innerHTML = '';
  }

  function showFeedback(kind, title, items) {
    feedback.hidden = false;
    feedback.className = 'feedback-box ' + kind;
    var html = '<strong>' + esc(title) + '</strong>';
    if (items && items.length) {
      html += '<ul>' + items.map(function (it) { return '<li>' + esc(it) + '</li>'; }).join('') + '</ul>';
    }
    feedback.innerHTML = html;
  }

  function selectedGoals() {
    var checked = [];
    form.querySelectorAll('input[name="goal"]:checked').forEach(function (el) {
      checked.push(el.value);
    });
    return checked;
  }

  function buildRequest() {
    var goals = selectedGoals();
    var timeout = document.getElementById('timeout-seconds').value || '240';
    var javaHome = document.getElementById('java-home').value.trim();
    var offline = document.getElementById('opt-offline').checked;
    var useDocker = document.getElementById('opt-docker').checked;

    if (sourceMode === 'zip') {
      var fd = new FormData();
      var pName = document.getElementById('zip-project-name').value.trim();
      if (pName) fd.append('projectName', pName);
      fd.append('goals', goals.join(','));
      fd.append('timeoutSeconds', timeout);
      if (javaHome) fd.append('javaHome', javaHome);
      fd.append('offline', offline ? 'true' : 'false');
      fd.append('useDocker', useDocker ? 'true' : 'false');
      if (preZipInput.files[0]) fd.append('preZip', preZipInput.files[0]);
      if (brkZipInput.files[0]) fd.append('breakingZip', brkZipInput.files[0]);
      return { body: fd, headers: {} };
    }

    return {
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        repoUrl: document.getElementById('repo-url').value.trim(),
        preRef: document.getElementById('pre-ref').value.trim(),
        breakingRef: document.getElementById('breaking-ref').value.trim(),
        goals: goals.join(','),
        timeoutSeconds: timeout,
        javaHome: javaHome,
        offline: offline,
        useDocker: useDocker
      })
    };
  }

  async function checkHealth() {
    var base = getApiBase();
    if (!/^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/.test(base)) {
      healthDot.className = 'health-dot err';
      healthTitle.textContent = 'Blocked non-loopback backend URL';
      healthMeta.textContent = 'Use http://127.0.0.1:8090';
      backendHealthy = false;
      offlineHelp.hidden = false;
      return;
    }
    localStorage.setItem(STORAGE_KEY_API, base);

    try {
      var res = await fetch(apiUrl('/api/health'));
      if (!res.ok) throw new Error('HTTP ' + res.status);
      var data = await res.json();
      backendHealthy = true;
      var env = data.environment || {};
      dockerAccessible = Boolean(env.dockerDaemonAccessible);
      healthDot.className = 'health-dot ok';
      healthTitle.textContent = 'Local backend connected (127.0.0.1)';
      healthMeta.textContent = 'Java ' + (env.javaVersion || '?') + ' · ' + (env.mavenVersion || 'Maven') + ' · Docker: ' + (dockerAccessible ? 'accessible' : 'unavailable');
      dockerHint.textContent = dockerAccessible
        ? 'Docker daemon reported accessible on this host.'
        : 'Docker daemon is not accessible on this host; leaving this unchecked uses local temporary-copy execution.';
      offlineHelp.hidden = true;
      loadJobs();
    } catch (e) {
      backendHealthy = false;
      healthDot.className = 'health-dot err';
      healthTitle.textContent = 'Local backend unreachable';
      healthMeta.textContent = 'Start BumpTrace server locally to run analyses';
      offlineHelp.hidden = false;
    }
  }

  async function runValidate() {
    clearFeedback();
    if (!backendHealthy) {
      showFeedback('err', 'Local backend is not running.', ['Start the server with the command above and click Check.']);
      return false;
    }
    if (!getApiToken()) {
      requireTokenFeedback();
      return false;
    }
    if (selectedGoals().length === 0) {
      showFeedback('err', 'Select at least one Maven goal.');
      return false;
    }
    var req = buildRequest();
    validateBtn.disabled = true;
    try {
      var res = await fetch(apiUrl('/api/validate'), { method: 'POST', headers: authHeaders(req.headers), body: req.body });
      if (res.status === 401) {
        requireTokenFeedback();
        return false;
      }
      var data = await res.json();
      if (data.valid) {
        var warns = (data.warnings || []).filter(function (w) { return w.indexOf('NOT a secure sandbox') === -1; });
        var detail = [];
        var cfg = data.normalizedConfig || {};
        if (cfg.sourceMode === 'github') {
          detail.push('GitHub: ' + cfg.repoUrl + ' (' + cfg.preRef + ' → ' + cfg.breakingRef + ')');
        } else if (cfg.preZip && cfg.breakingZip) {
          detail.push('Known-good ZIP: ' + cfg.preZip.filename + ' (' + cfg.preZip.entries + ' entries)');
          detail.push('Breaking ZIP: ' + cfg.breakingZip.filename + ' (' + cfg.breakingZip.entries + ' entries)');
        }
        detail.push('Goals: ' + (cfg.goals || []).join(' ') + ' · Timeout: ' + cfg.timeoutSeconds + 's');
        warns.forEach(function (w) { detail.push('Warning: ' + w); });
        showFeedback(warns.length ? 'warn' : 'ok', 'Preflight validation passed.', detail);
        return true;
      } else {
        showFeedback('err', 'Validation failed.', data.errors || ['Please check your inputs.']);
        return false;
      }
    } catch (e) {
      showFeedback('err', 'Validation request failed.', [e.message || String(e)]);
      return false;
    } finally {
      validateBtn.disabled = false;
    }
  }

  async function submitJob(ev) {
    ev.preventDefault();
    if (isSubmitting) return;
    clearFeedback();
    if (!backendHealthy) {
      showFeedback('err', 'Local backend is not running.', ['Start the local BumpTrace server first.']);
      return;
    }
    if (!getApiToken()) {
      requireTokenFeedback();
      return;
    }
    if (selectedGoals().length === 0) {
      showFeedback('err', 'Select at least one Maven goal.');
      return;
    }
    var req = buildRequest();
    isSubmitting = true;
    submitBtn.disabled = true;
    validateBtn.disabled = true;
    try {
      var res = await fetch(apiUrl('/api/jobs'), { method: 'POST', headers: authHeaders(req.headers), body: req.body });
      if (res.status === 401) {
        requireTokenFeedback();
        return;
      }
      var data = await res.json();
      if (!res.ok) {
        showFeedback('err', data.error || 'Submission rejected.', data.errors || []);
        return;
      }
      showFeedback('ok', 'Job submitted.', ['Job ID: ' + data.jobId + ' — polling live backend status and logs.']);
      selectJob(data.jobId);
      loadJobs();
    } catch (e) {
      showFeedback('err', 'Submission failed.', [e.message || String(e)]);
    } finally {
      isSubmitting = false;
      submitBtn.disabled = false;
      validateBtn.disabled = false;
    }
  }

  function badgeClassFor(status) {
    if (status === 'SUCCEEDED') return 'badge-pass';
    if (status === 'FAILED') return 'badge-fail';
    if (status === 'ENVIRONMENT_ERROR') return 'badge-warn';
    return 'badge-accent';
  }

  function updateStepper(status) {
    var steps = document.querySelectorAll('.stage-step');
    var order = ['QUEUED', 'PREPARING_WORKSPACES', 'RUNNING_ANALYSIS', 'COMPLETE'];
    var idx = order.indexOf(status);
    if (status === 'VALIDATING') idx = 0;
    if (TERMINAL_STATES[status]) idx = 3;

    steps.forEach(function (el) {
      var s = el.getAttribute('data-stage');
      var sIdx = order.indexOf(s);
      el.classList.remove('is-active', 'is-done', 'is-err');
      if (TERMINAL_STATES[status]) {
        if (sIdx < 3) el.classList.add('is-done');
        else el.classList.add(status === 'SUCCEEDED' ? 'is-done' : 'is-err');
      } else if (idx >= 0) {
        if (sIdx < idx) el.classList.add('is-done');
        else if (sIdx === idx) el.classList.add('is-active');
      }
    });
  }

  function selectJob(jobId) {
    activeJobId = jobId;
    localStorage.setItem(STORAGE_KEY_JOB, jobId);
    if (window.location.hash !== '#job=' + jobId) {
      history.replaceState(null, '', '#job=' + jobId);
    }
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
    pollActiveJob();
  }

  async function openProtectedReport(path, contentType, downloadName) {
    if (!getApiToken()) {
      requireTokenFeedback();
      return;
    }
    try {
      var res = await fetch(apiUrl(path), { headers: authHeaders() });
      if (res.status === 401) {
        requireTokenFeedback();
        return;
      }
      if (!res.ok) {
        var msg = 'HTTP ' + res.status;
        try {
          var err = await res.json();
          if (err && err.error) msg = err.error;
        } catch (ignored) {}
        showFeedback('err', 'Could not open report.', [msg]);
        return;
      }
      var raw = await res.text();
      var blob = new Blob([raw], { type: contentType });
      var blobUrl = URL.createObjectURL(blob);
      if (downloadName) {
        var a = document.createElement('a');
        a.href = blobUrl;
        a.download = downloadName;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(function () { URL.revokeObjectURL(blobUrl); }, 5000);
      } else {
        window.open(blobUrl, '_blank', 'noopener,noreferrer');
        setTimeout(function () { URL.revokeObjectURL(blobUrl); }, 60000);
      }
    } catch (e) {
      showFeedback('err', 'Failed to retrieve report.', [e.message || String(e)]);
    }
  }

  async function pollActiveJob() {
    if (!activeJobId || !backendHealthy) return;
    if (!getApiToken()) {
      statusBadge.className = 'badge badge-warn';
      statusBadge.textContent = 'Token required';
      stageMsg.textContent = 'Paste the local API token printed by `bumptrace server` to inspect job status and logs.';
      return;
    }
    try {
      var hdrs = authHeaders();
      var [jobRes, logsRes] = await Promise.all([
        fetch(apiUrl('/api/jobs/' + encodeURIComponent(activeJobId)), { headers: hdrs }),
        fetch(apiUrl('/api/jobs/' + encodeURIComponent(activeJobId) + '/logs'), { headers: hdrs })
      ]);
      if (jobRes.status === 401) {
        statusBadge.className = 'badge badge-warn';
        statusBadge.textContent = 'Unauthorized';
        stageMsg.textContent = 'API token rejected (HTTP 401). Update the token field above.';
        return;
      }
      if (jobRes.status === 404) {
        localStorage.removeItem(STORAGE_KEY_JOB);
        activeJobId = null;
        activeJobData = null;
        openHtmlBtn.disabled = true;
        openJsonBtn.disabled = true;
        downloadJsonBtn.disabled = true;
        return;
      }
      var job = await jobRes.json();
      activeJobData = job;
      var logsText = logsRes.ok ? await logsRes.text() : '';

      statusBadge.className = 'badge ' + badgeClassFor(job.status);
      statusBadge.textContent = job.status === 'SUCCEEDED' ? 'SUCCEEDED (report ready)' : job.status;
      stageMsg.textContent = job.stageMessage || '';
      updateStepper(job.status);

      metaBlock.hidden = false;
      jobIdText.textContent = job.jobId;
      if (job.summaryVerdict) {
        verdictRow.hidden = false;
        verdictText.textContent = job.summaryVerdict;
      } else {
        verdictRow.hidden = true;
      }
      if (job.errorMessage) {
        errorRow.hidden = false;
        errorRow.textContent = 'Error: ' + job.errorMessage;
      } else {
        errorRow.hidden = true;
      }

      openHtmlBtn.disabled = !job.hasHtmlReport;
      openJsonBtn.disabled = !job.hasJsonReport;
      downloadJsonBtn.disabled = !job.hasJsonReport;

      var wasAtBottom = (logOutput.scrollHeight - logOutput.scrollTop - logOutput.clientHeight) < 32;
      logOutput.textContent = logsText || 'Waiting for backend log output...';
      if (wasAtBottom || !TERMINAL_STATES[job.status]) {
        logOutput.scrollTop = logOutput.scrollHeight;
      }
      logUpdated.textContent = 'Updated ' + new Date().toLocaleTimeString();

      if (!TERMINAL_STATES[job.status]) {
        pollTimer = setTimeout(pollActiveJob, 1500);
      } else {
        loadJobs();
      }
    } catch (e) {
      logUpdated.textContent = 'Polling paused: ' + (e.message || 'network error');
    }
  }

  async function loadJobs() {
    if (!backendHealthy) return;
    if (!getApiToken()) {
      jobsBody.innerHTML = '<tr><td colspan="6" style="color:var(--text-secondary)">Enter the local API token printed by <code>bumptrace server</code> to view persisted jobs.</td></tr>';
      return;
    }
    try {
      var res = await fetch(apiUrl('/api/jobs'), { headers: authHeaders() });
      if (res.status === 401) {
        jobsBody.innerHTML = '<tr><td colspan="6" style="color:var(--failure)">API token rejected (HTTP 401). Check the token printed by <code>bumptrace server</code>.</td></tr>';
        return;
      }
      if (!res.ok) return;
      var data = await res.json();
      var jobs = data.jobs || [];
      if (!jobs.length) {
        jobsBody.innerHTML = '<tr><td colspan="6" style="color:var(--text-secondary)">No local jobs recorded yet.</td></tr>';
        return;
      }
      jobsBody.innerHTML = jobs.map(function (j) {
        var created = j.createdAt ? j.createdAt.replace('T', ' ').slice(0, 19) + 'Z' : '';
        var actions = '<button type="button" class="inline-btn" data-select-job="' + esc(j.jobId) + '">Inspect</button>';
        if (j.hasHtmlReport) {
          actions += ' <button type="button" class="inline-btn" data-open-html="' + esc(j.links.reportHtml) + '">HTML</button>';
        }
        if (TERMINAL_STATES[j.status]) {
          actions += ' <button type="button" class="inline-btn danger" data-delete-job="' + esc(j.jobId) + '">Delete</button>';
        }
        return '<tr>' +
          '<td><code>' + esc(j.projectName) + '</code><div style="font-size:11.5px;color:var(--text-secondary)">' + esc(j.preRef) + ' &rarr; ' + esc(j.breakingRef) + '</div></td>' +
          '<td>' + esc(j.sourceMode) + '</td>' +
          '<td><span class="badge ' + badgeClassFor(j.status) + '">' + esc(j.status) + '</span></td>' +
          '<td><code>' + esc((j.goals || []).join(' ')) + '</code></td>' +
          '<td class="mono" style="font-size:11.5px">' + esc(created) + '</td>' +
          '<td style="white-space:nowrap">' + actions + '</td>' +
          '</tr>';
      }).join('');

      jobsBody.querySelectorAll('[data-select-job]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          selectJob(btn.getAttribute('data-select-job'));
        });
      });
      jobsBody.querySelectorAll('[data-open-html]').forEach(function (btn) {
        btn.addEventListener('click', function () {
          openProtectedReport(btn.getAttribute('data-open-html'), 'text/html; charset=utf-8');
        });
      });
      jobsBody.querySelectorAll('[data-delete-job]').forEach(function (btn) {
        btn.addEventListener('click', async function () {
          var id = btn.getAttribute('data-delete-job');
          var delRes = await fetch(apiUrl('/api/jobs/' + encodeURIComponent(id)), {
            method: 'DELETE',
            headers: authHeaders()
          });
          if (delRes.status === 401) {
            requireTokenFeedback();
            return;
          }
          if (!delRes.ok) {
            var err = await delRes.json().catch(function () { return {}; });
            showFeedback('err', 'Could not delete job.', [err.error || ('HTTP ' + delRes.status)]);
            return;
          }
          if (activeJobId === id) {
            localStorage.removeItem(STORAGE_KEY_JOB);
            activeJobId = null;
            activeJobData = null;
            openHtmlBtn.disabled = true;
            openJsonBtn.disabled = true;
            downloadJsonBtn.disabled = true;
            statusBadge.className = 'badge badge-neutral';
            statusBadge.textContent = 'Idle';
            stageMsg.textContent = 'Job deleted.';
            metaBlock.hidden = true;
            logOutput.textContent = 'No job selected yet.';
          }
          loadJobs();
        });
      });
    } catch (ignored) {}
  }

  // Event bindings
  validateBtn.addEventListener('click', runValidate);
  form.addEventListener('submit', submitJob);
  openHtmlBtn.addEventListener('click', function () {
    if (activeJobData && activeJobData.hasHtmlReport) {
      openProtectedReport(activeJobData.links.reportHtml, 'text/html; charset=utf-8');
    }
  });
  openJsonBtn.addEventListener('click', function () {
    if (activeJobData && activeJobData.hasJsonReport) {
      openProtectedReport(activeJobData.links.reportJson, 'application/json; charset=utf-8');
    }
  });
  downloadJsonBtn.addEventListener('click', function () {
    if (activeJobData && activeJobData.hasJsonReport) {
      openProtectedReport(activeJobData.links.reportJson, 'application/json; charset=utf-8',
        'bumptrace-' + activeJobData.jobId + '.json');
    }
  });
  tokenApplyBtn.addEventListener('click', function () {
    saveApiToken(apiTokenInput.value);
    clearFeedback();
    if (backendHealthy) {
      loadJobs();
      if (activeJobId) pollActiveJob();
    } else {
      checkHealth();
    }
  });
  tokenClearBtn.addEventListener('click', function () {
    apiTokenInput.value = '';
    saveApiToken('');
    loadJobs();
  });
  apiTokenInput.addEventListener('keydown', function (ev) {
    if (ev.key === 'Enter') {
      ev.preventDefault();
      tokenApplyBtn.click();
    }
  });
  document.getElementById('health-refresh-btn').addEventListener('click', function () {
    checkHealth().then(function () {
      if (activeJobId && backendHealthy) pollActiveJob();
    });
  });
  document.getElementById('refresh-jobs-btn').addEventListener('click', loadJobs);

  // Boot: restore API base, session token & any persisted active job from URL hash or localStorage
  apiBaseInput.value = defaultApiBase();
  apiTokenInput.value = sessionStorage.getItem(SESSION_KEY_TOKEN) || '';
  var hashMatch = (window.location.hash || '').match(/^#job=([a-f0-9-]{8,64})$/);
  var savedJob = hashMatch ? hashMatch[1] : localStorage.getItem(STORAGE_KEY_JOB);
  checkHealth().then(function () {
    if (savedJob && backendHealthy) {
      selectJob(savedJob);
    }
  });
})();
