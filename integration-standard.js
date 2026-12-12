// The bundled Markdown is the single source for the page, copy and download.
const guide = { document: null, loading: false, error: '' };
const escape = value => String(value).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#039;' }[c]));
const inline = value => value.split(/(`[^`]+`|\*\*[^*]+\*\*)/g).map(part =>
  part.startsWith('`') ? `<code>${escape(part.slice(1, -1))}</code>` :
  part.startsWith('**') ? `<strong>${escape(part.slice(2, -2))}</strong>` : escape(part)).join('');

export async function loadIntegrationStandard(api) {
  if (guide.document || guide.loading) return;
  guide.loading = true; guide.error = '';
  try {
    const document = await api('/integration-standard');
    if (typeof document.markdown !== 'string' || !document.markdown.trim()) throw new Error('接入标准内容为空');
    guide.document = document;
  } catch (error) { guide.error = error.message; }
  finally { guide.loading = false; }
}

// Only the Markdown constructs used in this repository document are supported.
// All text is escaped; raw HTML, images and executable links are never rendered.
function renderMarkdown(markdown) {
  const lines = markdown.replace(/\r\n/g, '\n').split('\n'), html = [], toc = [];
  const cells = line => line.trim().replace(/^\||\|$/g, '').split('|').map(cell => cell.trim());
  const startsBlock = line => /^(#{1,3} |```|\||- |\d+\. )/.test(line);
  for (let i = 0; i < lines.length;) {
    const line = lines[i];
    if (!line.trim()) { i++; continue; }
    if (line.startsWith('```')) {
      const language = line.slice(3).trim(), code = []; i++;
      while (i < lines.length && !lines[i].startsWith('```')) code.push(lines[i++]);
      if (i < lines.length) i++;
      html.push(`<div class="standard-code"><span>${escape(language || '示例')}</span><pre><code>${escape(code.join('\n'))}</code></pre></div>`);
      continue;
    }
    const heading = line.match(/^(#{1,3}) (.+)$/);
    if (heading) {
      i++;
      if (heading[1].length === 1) continue;
      const id = `standard-section-${toc.length + 1}`, level = heading[1].length;
      toc.push({ id, label: heading[2], level });
      html.push(`<h${level} id="${id}" tabindex="-1">${inline(heading[2])}</h${level}>`);
      continue;
    }
    if (line.startsWith('|') && i + 1 < lines.length && cells(lines[i + 1]).every(cell => /^:?-{3,}:?$/.test(cell))) {
      const header = cells(line); i += 2;
      const rows = [];
      while (i < lines.length && lines[i].startsWith('|')) rows.push(cells(lines[i++]));
      html.push(`<div class="standard-table" tabindex="0" role="region" aria-label="接口字段表格，可横向滚动"><table><thead><tr>${header.map(cell => `<th scope="col">${inline(cell)}</th>`).join('')}</tr></thead><tbody>${rows.map(row => `<tr>${row.map(cell => `<td>${inline(cell)}</td>`).join('')}</tr>`).join('')}</tbody></table></div>`);
      continue;
    }
    const list = line.match(/^(- |\d+\. )(.+)$/);
    if (list) {
      const ordered = list[1] !== '- ', tag = ordered ? 'ol' : 'ul', items = [];
      const pattern = ordered ? /^\d+\. (.+)$/ : /^- (.+)$/;
      while (i < lines.length && pattern.test(lines[i])) items.push(lines[i++].replace(pattern, '$1'));
      html.push(`<${tag}>${items.map(item => `<li>${inline(item)}</li>`).join('')}</${tag}>`);
      continue;
    }
    const paragraph = [line]; i++;
    while (i < lines.length && lines[i].trim() && !startsBlock(lines[i])) paragraph.push(lines[i++]);
    html.push(`<p>${inline(paragraph.join(' '))}</p>`);
  }
  return { html: html.join(''), toc };
}

export function integrationStandardView() {
  const document = guide.document;
  const header = `<div class="hero-row compact standard-hero"><div><p class="section-kicker">PROJECT INTEGRATION · V1</p><h2>第三方项目接入标准</h2><p class="muted">交给项目开发者的一份接入约定：指定账号或渠道答题、自动隔离、安全恢复。</p></div><div class="standard-actions"><button id="copy-standard" class="secondary-button" ${document ? '' : 'disabled'}>复制全文</button><button id="download-standard" class="primary-button small" ${document ? '' : 'disabled'}>下载 Markdown</button></div></div>`;
  if (!document) return `<div class="view-body">${header}<section class="panel standard-status" role="status">${guide.error ? `<p>${escape(guide.error)}</p><button id="retry-standard" class="secondary-button">重新加载</button>` : '<p>正在加载接入标准…</p>'}</section></div>`;
  const rendered = renderMarkdown(document.markdown);
  return `<div class="view-body">${header}<div class="standard-summary"><span>4 项必需能力</span><span>1 项可选模型目录</span><span>含字段示例与验收清单</span></div><div class="standard-layout"><aside class="panel standard-toc" aria-label="文档目录"><strong>文档目录</strong>${rendered.toc.map(item => `<button data-standard-section="${item.id}" class="${item.level === 3 ? 'standard-subsection' : ''}">${escape(item.label)}</button>`).join('')}</aside><article class="panel standard-article" aria-label="第三方项目接入标准正文">${rendered.html}</article></div></div>`;
}

export function bindIntegrationStandardEvents({ perform, notice, reload }) {
  document.querySelectorAll('[data-standard-section]').forEach(button => button.addEventListener('click', () => {
    const section = document.getElementById(button.dataset.standardSection);
    section?.scrollIntoView({ block: 'start' }); section?.focus({ preventScroll: true });
  }));
  document.querySelector('#retry-standard')?.addEventListener('click', () => perform(reload));
  document.querySelector('#copy-standard')?.addEventListener('click', () => perform(async () => {
    await navigator.clipboard.writeText(guide.document.markdown); notice('接入标准全文已复制');
  }));
  document.querySelector('#download-standard')?.addEventListener('click', () => {
    const url = URL.createObjectURL(new Blob([guide.document.markdown], { type: 'text/markdown;charset=utf-8' }));
    const link = document.createElement('a'); link.href = url; link.download = 'poolguard-integration-standard-v1.md';
    document.body.appendChild(link); link.click(); link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  });
}
