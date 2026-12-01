import { useEffect, useId, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Alert, Button, Card, ConfigProvider, Empty, Form, Input, Spin, Table, Tag } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import 'antd/dist/reset.css';
import './admin.css';

const FILE_LIMIT = 4 * 1024 * 1024;
const APK_LIMIT = 128 * 1024 * 1024;
const APK_MIME = 'application/vnd.android.package-archive';
const dates = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' });
const sizes = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 });
const messages = {
  'Invalid IAG cue project': '编排格式无效，请选择编排器导出的 .iagcue.json。',
  'Project exceeds 4 MiB': '编排文件不能超过 4 MiB。',
  "Account's cloud project storage is full": '账号的云端编排空间已满。',
};

async function request(path, { method = 'GET', body, apk, csrf, version, signal } = {}) {
  const headers = {};
  if (apk) headers['Content-Type'] = APK_MIME;
  else if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (csrf) headers['X-IAG-CSRF'] = csrf;
  if (version) headers['If-Match'] = version;
  const response = await fetch('api/' + path, {
    method, headers, credentials: 'same-origin', signal,
    body: apk ?? (body === undefined ? undefined : JSON.stringify(body)),
  });
  const data = await response.json().catch(() => null);
  if (!response.ok || !data) {
    const fallback = apk && response.status === 413 ? 'APK 不能超过 128 MiB。' : '服务暂时不可用，请稍后重试。';
    const error = new Error(messages[data?.message] || data?.message || fallback);
    error.status = response.status;
    throw error;
  }
  return data;
}

function Login({ onLogin, pending, error }) {
  return (
    <main className="main login-layout">
      <Card className="login-card">
        <h1 id="sign-in-title">IAG 管理登录</h1>
        <p className="muted">登录后管理云端编排和 App 版本。</p>
        <Form layout="vertical" name="sign-in" method="post" action="api/login" aria-labelledby="sign-in-title"
          onFinish={onLogin} requiredMark={false} disabled={pending} scrollToFirstError={{ focus: true }}>
          <Form.Item label="账号" name="openId" rules={[{ required: true, whitespace: true, message: '请输入账号' }]}>
            <Input name="openId" maxLength={128} autoComplete="username" autoCapitalize="none" spellCheck={false} enterKeyHint="next" />
          </Form.Item>
          <Form.Item label="登录密钥" name="secret" rules={[{ required: true, message: '请输入登录密钥' }]}>
            <Input.Password name="secret" maxLength={256} autoComplete="current-password" enterKeyHint="go" />
          </Form.Item>
          {error && <Alert className="form-alert" type="error" showIcon title={error} role="alert" />}
          <Button type="primary" htmlType="submit" size="large" block loading={pending}>登录</Button>
        </Form>
      </Card>
    </main>
  );
}

function Dialog({ title, pending, onDismiss, children }) {
  const ref = useRef(null);
  const titleId = useId();
  useEffect(() => {
    const dialog = ref.current;
    dialog.showModal();
    return () => { if (dialog.open) dialog.close(); };
  }, []);
  return (
    <dialog ref={ref} className="editor" aria-labelledby={titleId} onClose={onDismiss}
      onCancel={(event) => { if (pending) event.preventDefault(); }}>
      <h1 id={titleId}>{title}</h1>
      {children(() => ref.current?.close(), titleId)}
    </dialog>
  );
}

function ProjectEditor({ row, pending, error, onDismiss, onSave }) {
  const [form] = Form.useForm();
  const [file, setFile] = useState(null);
  const [fileError, setFileError] = useState('');
  const [reading, setReading] = useState(false);
  const inputId = useId();
  const helpId = useId();

  async function pickFile(event) {
    const selected = event.target.files[0];
    setFile(null);
    setFileError('');
    if (!selected) return;
    if (selected.size > FILE_LIMIT) {
      setFileError('编排文件不能超过 4 MiB。');
      return;
    }
    setReading(true);
    try {
      const project = JSON.parse((await selected.text()).replace(/^\uFEFF/, ''));
      if (!Array.isArray(project?.cues) || !project.fps) throw new Error('Invalid cue file');
      setFile(project);
      if (!row && !form.getFieldValue('name')?.trim()) {
        const title = typeof project.timeline_name === 'string' ? project.timeline_name.trim() : '';
        form.setFieldValue('name', (title || selected.name.replace(/(?:\.iagcue)?\.json$/i, '')).slice(0, 160));
      }
    } catch {
      setFileError('请选择编排器导出的有效 .iagcue.json。');
    } finally {
      setReading(false);
    }
  }

  return (
    <Dialog title={row ? '编辑编排' : '新增编排'} pending={pending || reading} onDismiss={onDismiss}>
      {(close) => (
        <Form form={form} layout="vertical" name="project" initialValues={{ name: row?.name || '' }}
          requiredMark={false} disabled={pending || reading} scrollToFirstError={{ focus: true }}
          onFinish={async ({ name }) => {
            if (fileError) return;
            if (!row && !file) {
              setFileError('请先选择一个编排文件。');
              document.getElementById(inputId)?.focus();
              return;
            }
            const body = row ? { name: name.trim(), ...(file ? { project: file } : {}) }
              : { project: { ...file, timeline_name: name.trim() } };
            if (await onSave(body)) close();
          }}>
          <Form.Item label="工程名称" name="name" rules={[{ required: true, whitespace: true, message: '请输入工程名称' }]}>
            <Input name="name" maxLength={160} />
          </Form.Item>
          <div className="file-field">
            <label htmlFor={inputId}>{row ? '替换编排文件（可选）' : '编排文件'}</label>
            <input id={inputId} className="project-picker" name="projectFile" type="file" accept=".iagcue.json,.json,application/json"
              aria-describedby={helpId} aria-invalid={Boolean(fileError)} aria-required={!row}
              disabled={pending || reading} onChange={pickFile} />
            <small id={helpId} className="muted">选择编排器导出的 .iagcue.json，最大 4 MiB。</small>
          </div>
          {fileError && <Alert className="form-alert" type="error" showIcon title={fileError} role="alert" />}
          {error && <Alert className="form-alert" type="error" showIcon title={error} role="alert" />}
          <div className="dialog-actions">
            <Button htmlType="button" onClick={close} disabled={pending || reading}>取消</Button>
            <Button type="primary" htmlType="submit" disabled={pending || reading} loading={pending || reading}>保存</Button>
          </div>
        </Form>
      )}
    </Dialog>
  );
}

function DeleteDialog({ row, pending, error, onDismiss, onDelete }) {
  return (
    <Dialog title="永久删除云端工程" pending={pending} onDismiss={onDismiss}>
      {(close) => <>
        <p>删除「{row.name}」后，手机刷新云端列表时将移除它。已下载的本地副本可继续使用。</p>
        {error && <Alert className="form-alert" type="error" showIcon title={error} role="alert" />}
        <div className="dialog-actions">
          <Button onClick={close} disabled={pending}>取消</Button>
          <Button type="primary" danger loading={pending} onClick={async () => { if (await onDelete()) close(); }}>确认删除</Button>
        </div>
      </>}
    </Dialog>
  );
}

function versionTitle(row) {
  return row.versionName ? 'v' + row.versionName : '版本号 ' + row.versionCode;
}

function VersionEditor({ row, pending, error, onDismiss, onSave, onInput }) {
  const [invalid, setInvalid] = useState(false);

  async function submit(event, close) {
    event.preventDefault();
    const form = event.currentTarget;
    const input = form.elements.namedItem('apk');
    const value = row ? form.elements.namedItem('notes').value : input.files[0];
    if (!row && (!value?.size || value.size > APK_LIMIT || !value.name.toLowerCase().endsWith('.apk'))) {
      setInvalid(true);
      input.focus();
      return;
    }
    if (await onSave(value)) close();
  }

  return (
    <Dialog title={row ? '编辑 ' + versionTitle(row) + ' 备注' : '上传新版本'} pending={pending} onDismiss={onDismiss}>
      {(close, titleId) => (
        <form action={row ? 'api/releases/' + row.versionCode + '/notes' : 'api/releases'} method="post"
          aria-labelledby={titleId} onSubmit={(event) => submit(event, close)}
          onInput={() => { setInvalid(false); onInput(); }}>
          {row ? <div className="file-field">
            <label htmlFor="version-notes">版本备注</label>
            <Input.TextArea id="version-notes" name="notes" defaultValue={row.notes} rows={4} maxLength={1000}
              disabled={pending} aria-describedby="version-notes-help" />
            <small className="muted" id="version-notes-help">可记录改动和发布说明，最多 1000 字。备注仅在后台显示。</small>
          </div> : <div className="file-field">
            <label htmlFor="release-apk">直装版 APK（必填）</label>
            <input className="project-picker release-picker" id="release-apk" name="apk" type="file"
              accept={'.apk,' + APK_MIME} required disabled={pending} aria-invalid={invalid || undefined}
              aria-describedby={invalid ? 'release-help release-file-error' : 'release-help'} />
            <small className="muted" id="release-help">选择与线上签名相同的直装 APK，最大 128 MiB。发布成功后，手机可检查更新。</small>
          </div>}
          {invalid && <Alert id="release-file-error" className="form-alert" type="error" showIcon role="alert"
            title="请选择不超过 128 MiB 的有效 .apk 文件。" />}
          {error && <Alert className="form-alert" type="error" showIcon role="alert" title={error} />}
          <div role="status">{pending && !row && <p className="status-line muted">正在上传并校验 APK…</p>}</div>
          <div className="dialog-actions">
            <Button htmlType="button" onClick={close} disabled={pending}>取消</Button>
            <Button type="primary" htmlType="submit" loading={pending} disabled={pending}>{row ? '保存备注' : '校验并发布'}</Button>
          </div>
        </form>
      )}
    </Dialog>
  );
}

function VersionManager({ csrf, pending, perform }) {
  const [catalog, setCatalog] = useState(null);
  const [problem, setProblem] = useState('');
  const [notice, setNotice] = useState('');
  const [revision, setRevision] = useState(0);
  const [editor, setEditor] = useState(null);
  const [editorError, setEditorError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    request('releases', { signal: controller.signal })
      .then((result) => {
        if (!controller.signal.aborted) {
          setCatalog(result);
          setProblem('');
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted) {
          setProblem(error.status === 401 ? '登录已过期，请刷新网页。' : error.message);
        }
      });
    return () => controller.abort();
  }, [revision]);

  function openEditor(row) {
    setNotice('');
    setEditorError('');
    setEditor({ row });
  }

  function save(value) {
    setEditorError('');
    return perform(async () => {
      const row = editor.row;
      if (row) {
        const saved = await request('releases/' + row.versionCode + '/notes', { method: 'PATCH', body: { notes: value }, csrf });
        setNotice('已保存 ' + versionTitle(row) + ' 的备注。');
        setCatalog((previous) => previous && { ...previous, versions: previous.versions.map((version) =>
          version.versionCode === row.versionCode ? { ...version, notes: saved.notes } : version) });
      } else {
        const result = await request('releases', { method: 'POST', apk: value, csrf });
        const name = versionTitle(result.latest);
        setNotice(result.changed ? name + ' 已发布。手机可以检查更新。' : name + ' 已是线上版本。');
      }
      setRevision((previous) => previous + 1);
    }, { onError: (error) => setEditorError(error.message) });
  }

  const versions = catalog?.versions;
  return (
    <section className="version-column" aria-labelledby="versions-title">
      <div className="page-heading">
        <h2 id="versions-title">版本管理</h2>
        <div className="page-actions">
          <Button disabled={pending} onClick={() => setRevision((previous) => previous + 1)}>刷新版本</Button>
          <Button type="primary" disabled={pending && !editor} onClick={() => openEditor(null)}>上传新版本</Button>
        </div>
      </div>
      <div className="version-feedback" role="status">
        {problem && <Alert className="status-line" type="error" title={problem} showIcon />}
        {notice && <Alert className="status-line" type="success" title={notice} showIcon />}
        {!catalog && !problem && <p className="muted">正在读取版本…</p>}
      </div>
      {versions?.length ? <ul className="list-panel version-list" aria-label="APK 版本">
        {versions.map((row) => (
          <li key={row.versionCode} className={row.current ? 'current-version' : undefined}>
            <div className="card-head">
              <h3>{versionTitle(row)}</h3>
              <Tag className={row.current ? 'enabled-tag' : undefined}>{row.current ? '当前线上' : '已归档'}</Tag>
            </div>
            <p className="version-meta muted">
              {row.versionName && <span>版本号 {row.versionCode}</span>}
              <span>{sizes.format(row.bytes / (1024 * 1024))} MiB</span>
              <span>入库 {dates.format(row.archivedAt)}</span>
            </p>
            {row.notes && <p className="version-notes">{row.notes}</p>}
            <div className="version-actions">
              <Button href={'api/releases/' + row.versionCode + '/apk'} download aria-label={'下载 ' + versionTitle(row) + ' APK'}>下载 APK</Button>
              <Button type="link" disabled={pending && !editor} aria-label={'编辑 ' + versionTitle(row) + ' 备注'} onClick={() => openEditor(row)}>编辑备注</Button>
            </div>
          </li>
        ))}
      </ul> : versions && <div className="list-panel">
        <Empty className="empty-list" image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无 APK 版本" />
      </div>}
      {editor && <VersionEditor row={editor.row} pending={pending} error={editorError} onInput={() => setEditorError('')}
        onDismiss={() => setEditor(null)} onSave={save} />}
    </section>
  );
}

function ProjectList({ rows, pending, edit, toggle, remove, download, publish }) {
  const actions = (row) => (
    <div className="row-actions">
      <Button type="link" disabled={pending} aria-label={'编辑 ' + row.name} onClick={() => edit(row)}>编辑</Button>
      {publish && <Button type="link" disabled={pending} aria-label={(row.published ? '取消公开 ' : '公开到 App ') + row.name}
        onClick={() => publish(row)}>{row.published ? '取消公开' : '公开到 App'}</Button>}
      <Button type="link" disabled={pending} aria-label={(row.enabled ? '停用 ' : '启用 ') + row.name} onClick={() => toggle(row)}>
        {row.enabled ? '停用' : '启用'}
      </Button>
      <Button type="link" disabled={pending} aria-label={'下载 ' + row.name} onClick={() => download(row)}>下载</Button>
      <Button type="link" danger disabled={pending} aria-label={'删除 ' + row.name} onClick={() => remove(row)}>删除</Button>
    </div>
  );
  const status = (row) => <Tag className={row.enabled && (row.published || !publish) ? 'enabled-tag' : undefined}>
    {row.enabled ? (publish ? (row.published ? 'App 可见' : '未公开') : '已启用') : '已停用'}
  </Tag>;
  const columns = [
    { title: '工程名称', dataIndex: 'name', key: 'name', rowScope: 'row', render: (name) => <span className="project-name">{name}</span> },
    { title: '创建时间', dataIndex: 'created_at', key: 'created', width: 175, render: (value) => dates.format(value) },
    { title: '状态', key: 'status', width: 90, render: (_, row) => status(row) },
    { title: '操作', key: 'actions', width: publish ? 324 : 236, render: (_, row) => actions(row) },
  ];
  if (!rows.length) return <Empty className="empty-list" image={Empty.PRESENTED_IMAGE_SIMPLE} description="此账号暂无云端工程" />;
  return (
    <div className="list-container">
      <div className="table-region" role="region" aria-label="云端工程表" tabIndex={0}>
        <Table columns={columns} dataSource={rows} rowKey="id" pagination={false} />
      </div>
      <ul className="project-cards" aria-label="云端工程">
        {rows.map((row) => (
          <li key={row.id}>
            <Card size="small" className="project-card">
              <div className="card-head"><h3 className="project-name">{row.name}</h3>{status(row)}</div>
              <p className="muted card-detail">{dates.format(row.created_at)}</p>
              {actions(row)}
            </Card>
          </li>
        ))}
      </ul>
    </div>
  );
}

function AdminApp() {
  const [snapshot, setSnapshot] = useState(null);
  const [initializing, setInitializing] = useState(true);
  const [pending, setPending] = useState(false);
  const [editor, setEditor] = useState(null);
  const [notice, setNotice] = useState(null);
  const [dialogError, setDialogError] = useState('');
  const busy = useRef(false);

  useEffect(() => {
    const controller = new AbortController();
    request('projects', { signal: controller.signal })
      .then(setSnapshot)
      .catch((error) => { if (error.name !== 'AbortError' && error.status !== 401) setNotice({ error: true, text: error.message }); })
      .finally(() => { if (!controller.signal.aborted) setInitializing(false); });
    return () => controller.abort();
  }, []);

  async function perform(operation, { dialog = false, login = false, onError } = {}) {
    if (busy.current) return false;
    busy.current = true;
    setPending(true);
    setNotice(null);
    setDialogError('');
    try {
      await operation();
      return true;
    } catch (error) {
      if (error.status === 401 && !login) {
        setSnapshot(null);
        setEditor(null);
        setNotice({ error: true, text: '登录已过期，请重新登录。' });
      } else if (dialog) {
        setDialogError(error.message);
      } else if (onError) {
        onError(error);
      } else {
        setNotice({ error: true, text: error.message });
      }
      return false;
    } finally {
      busy.current = false;
      setPending(false);
    }
  }

  function openEditor(kind, row) {
    setDialogError('');
    setEditor({ kind, row });
  }

  function write(method, row, body, message, dialog = false) {
    return perform(async () => {
      const result = await request(row ? 'projects/' + row.id : 'projects', {
        method, body, csrf: snapshot.csrf, version: row?.version,
      });
      setSnapshot((previous) => {
        const remaining = previous.projects.filter((project) => project.id !== (row?.id || result.id));
        if (method !== 'DELETE') remaining.push(result);
        remaining.sort((a, b) => b.created_at - a.created_at || b.id.localeCompare(a.id));
        return { ...previous, projects: remaining };
      });
      setNotice({ error: false, text: message });
    }, { dialog });
  }

  function download(row) {
    return perform(async () => {
      const { project } = await request('projects/' + row.id);
      const url = URL.createObjectURL(new Blob([JSON.stringify(project, null, 2)], { type: 'application/json' }));
      const link = document.createElement('a');
      link.href = url;
      link.download = row.name.replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_').slice(0, 80) + '.iagcue.json';
      document.body.appendChild(link);
      link.click();
      link.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    });
  }

  const rows = snapshot?.projects;
  return (
    <>
      <header className="topbar">
        <div className="topbar-inner">
          <div className="brand"><span className="brand-mark" aria-hidden="true" />IAG</div>
          {rows && <Button ghost disabled={pending} onClick={() => perform(async () => {
            await request('logout', { method: 'POST', csrf: snapshot.csrf });
            setSnapshot(null);
          })}>退出登录</Button>}
        </div>
      </header>
      {initializing ? <main className="main boot"><Spin tip="正在连接管理服务" size="large"><div className="loading-space" /></Spin></main>
        : !rows ? <Login pending={pending} error={notice?.text} onLogin={(values) => perform(async () => {
          await request('login', { method: 'POST', body: { ...values, openId: values.openId.trim() } });
          setSnapshot(await request('projects'));
        }, { login: true })} />
          : <main className="main admin-content">
            <h1 className="admin-title">IAG 管理后台</h1>
            <div className={snapshot.canRelease ? 'admin-grid' : undefined}>
              <section className="cloud-column" aria-labelledby="projects-title">
                <div className="page-heading">
                  <h2 id="projects-title">云端编排</h2>
                  <div className="page-actions">
                    <Button disabled={pending} onClick={() => perform(async () => { setSnapshot(await request('projects')); })}>刷新列表</Button>
                    <Button type="primary" disabled={pending} onClick={() => openEditor('create', null)}>新增编排</Button>
                  </div>
                </div>
                <div className="list-panel">
                  <div className="panel-summary"><span>{rows.length} 个工程</span><span>{snapshot.canPublish
                    ? rows.filter((row) => row.enabled && row.published).length + ' 个 App 可见'
                    : rows.filter((row) => row.enabled).length + ' 个已启用'}</span></div>
                  <ProjectList rows={rows} pending={pending} edit={(row) => openEditor('edit', row)} download={download}
                    publish={snapshot.canPublish ? (row) => write('PATCH', row, { published: !row.published },
                      row.published ? '已取消公开' : row.enabled ? '已公开到 App' : '已设置公开，启用后 App 可见') : null}
                    remove={(row) => openEditor('delete', row)} toggle={(row) => write('PATCH', row, { enabled: !row.enabled }, row.enabled ? '已停用工程' : '已启用工程')} />
                </div>
                {snapshot.canPublish && <p className="muted cloud-help">已公开且启用的工程，可在手机「编排 → 云端工程」刷新后下载。</p>}
                <div className="status-line" role="status" aria-live="polite">
                  {notice && <Alert type={notice.error ? 'error' : 'success'} title={notice.text} showIcon />}
                </div>
              </section>
              {snapshot.canRelease && <VersionManager csrf={snapshot.csrf} pending={pending} perform={perform} />}
            </div>
          </main>}
      {editor?.kind === 'delete' && <DeleteDialog row={editor.row} pending={pending} error={dialogError} onDismiss={() => setEditor(null)}
        onDelete={() => write('DELETE', editor.row, undefined, '已删除工程', true)} />}
      {editor && editor.kind !== 'delete' && <ProjectEditor row={editor.row} pending={pending} error={dialogError} onDismiss={() => setEditor(null)}
        onSave={(body) => write(editor.row ? 'PATCH' : 'POST', editor.row, body, editor.row ? '已保存编排' : '已新增编排', true)} />}
    </>
  );
}

createRoot(document.getElementById('root')).render(
  <ConfigProvider locale={zhCN} csp={{ nonce: document.querySelector('meta[name="csp-nonce"]').content }}
    theme={{ token: { colorPrimary: '#174e73', colorLink: '#174e73', colorError: '#b1262f', borderRadius: 8, fontFamily: 'inherit' } }}
    button={{ autoInsertSpace: false }}>
    <AdminApp />
  </ConfigProvider>,
);
