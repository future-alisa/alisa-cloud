import { useCallback, useEffect, useState, type FormEvent } from "react";
import { NavLink, useLocation } from "react-router-dom";
import { KeyRound, ShieldCheck } from "lucide-react";
import { useSession } from "../state";
import { Alert, Button, ErrorState, Loading, Modal, useToast } from "../ui";

const endpoint = "/api/v1/user/account-settings";

type TokenRow = {
  id: string; name: string; application: string; tenant: string;
  scopes: string[]; expiresAt: string; active: boolean; revoked: boolean;
};
type Settings = {
  twoFactorEnabled: boolean; enrollmentAvailable: boolean; tokensEnabled: boolean;
  tenantMode: boolean; maxDays: number; today: string;
  applications: Record<string, Record<string, string>>;
  tenants: { id: string; name: string }[]; tokens: TokenRow[];
};
type Enrollment = { ticket: string; qr: string; secret: string };
type Dialog = "enable" | "disable" | "create" | TokenRow;

function daysAfter(date: string, days: number) {
  const value = new Date(date + "T00:00:00Z");
  value.setUTCDate(value.getUTCDate() + days);
  return value.toISOString().slice(0, 10);
}

function message(error: unknown) {
  return error instanceof Error ? error.message : "操作失败，请重试";
}

export default function AccountSettings() {
  const { api } = useSession();
  const { pathname } = useLocation();
  const tokenPage = pathname.endsWith("/tokens");
  const [data, setData] = useState<Settings>();
  const [error, setError] = useState("");
  const [dialog, setDialog] = useState<Dialog>();
  const load = useCallback(async (signal?: AbortSignal) => {
    setError("");
    try {
      setData(await api<Settings>(endpoint, { signal }));
    } catch (error) {
      if (!signal?.aborted) setError(message(error));
    }
  }, [api]);
  useEffect(() => {
    const controller = new AbortController();
    void load(controller.signal);
    return () => controller.abort();
  }, [load]);
  if (error && !data) return <ErrorState message={error} retry={() => void load()} />;
  if (!data) return <Loading />;
  const apps = Object.keys(data.applications);
  const canCreate = data.tokensEnabled && apps.length > 0 && (!data.tenantMode || data.tenants.length > 0);
  return (
    <div className="account-settings">
      <aside className="account-settings-nav" aria-label="账号设置">
        <NavLink end to="/account/security"><ShieldCheck size={17} />两步验证</NavLink>
        <NavLink to="/account/security/tokens"><KeyRound size={17} />个人访问令牌</NavLink>
      </aside>
      <div className="account-settings-content">
        {error && <Alert>{error}</Alert>}
        {tokenPage ? (
          <>
            <header className="account-settings-heading">
              <div><h1>个人访问令牌</h1><p>管理供命令行和脚本使用的 API 凭据。</p></div>
              {canCreate && <Button variant="primary" onClick={() => setDialog("create")}>创建令牌</Button>}
            </header>
            {!canCreate && <Alert>{!data.tokensEnabled ? "当前环境尚未开放个人访问令牌。" :
              !apps.length ? "当前没有可授权的应用。" : "加入一个启用的租户后即可创建令牌。"}</Alert>}
            <section className="panel account-settings-list" aria-label="已有令牌">
              {data.tokens.length === 0 && <p className="account-settings-empty">还没有个人访问令牌。</p>}
              {data.tokens.map(row => (
                <div className="account-setting-row" key={row.id}>
                  <div className="account-setting-info">
                    <strong>{row.name}</strong>
                    <small>{row.application}{row.tenant && " · " + (data.tenants.find(t => t.id === row.tenant)?.name ?? row.tenant)}
                      {" · 到期 " + row.expiresAt.slice(0, 10) + "（UTC）"}</small>
                    <div className="account-setting-scopes">{row.scopes.map(scope => <code key={scope}>{scope}</code>)}</div>
                  </div>
                  <span className={row.active ? "account-state protected" : "account-state"}>
                    {row.revoked ? "已撤销" : row.active ? "有效" : "已过期"}
                  </span>
                  {!row.revoked && <Button variant="ghost" onClick={() => setDialog(row)}>撤销</Button>}
                </div>
              ))}
            </section>
          </>
        ) : (
          <>
            <header className="account-settings-heading">
              <div><h1>两步验证</h1><p>登录时使用身份验证器生成的动态验证码。</p></div>
            </header>
            <section className="panel account-settings-list">
              <div className="account-setting-row">
                <ShieldCheck size={22} aria-hidden="true" />
                <div className="account-setting-info"><strong>身份验证器</strong>
                  <small>{data.enrollmentAvailable || data.twoFactorEnabled ? "支持 Microsoft Authenticator 等验证码应用。" : "当前环境尚未开放绑定。"}</small>
                </div>
                <span className={data.twoFactorEnabled ? "account-state protected" : "account-state"}>
                  {data.twoFactorEnabled ? "已启用" : "未启用"}
                </span>
                {(data.twoFactorEnabled || data.enrollmentAvailable) && (
                  <Button variant={data.twoFactorEnabled ? "ghost" : "primary"} onClick={() => setDialog(data.twoFactorEnabled ? "disable" : "enable")}>
                    {data.twoFactorEnabled ? "关闭" : "设置"}
                  </Button>
                )}
              </div>
            </section>
          </>
        )}
      </div>
      {dialog && <SettingsDialog action={dialog} data={data} close={() => setDialog(undefined)} refresh={load} />}
    </div>
  );
}

function SettingsDialog({ action, data, close, refresh }: {
  action: Dialog; data: Settings; close: () => void; refresh: () => Promise<void>;
}) {
  const { api } = useSession();
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [application, setApplication] = useState(Object.keys(data.applications)[0] ?? "");
  const [enrollment, setEnrollment] = useState<Enrollment>();
  const [token, setToken] = useState("");
  const revoking = typeof action !== "string";
  const creating = action === "create";
  const title = revoking ? "撤销令牌" : creating ? "创建令牌" : action === "disable" ? "关闭两步验证"
    : enrollment ? "扫描绑定二维码" : "设置两步验证";
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const password = String(form.get("password") ?? "");
    const code = String(form.get("code") ?? "");
    setBusy(true);
    setError("");
    try {
      if (revoking) {
        await api(endpoint + "/tokens/" + encodeURIComponent(action.id), { method: "DELETE" });
      } else if (creating) {
        const result = await api<{ token: string }>(endpoint + "/tokens", {
          method: "POST", body: { application, password, code, name: form.get("name"),
            tenant: form.get("tenant"), scopes: form.getAll("scopes"), expiresOn: form.get("expiresOn") },
        });
        setToken(result.token);
        await refresh();
        return;
      } else if (action === "enable" && !enrollment) {
        const result = await api<Enrollment>(endpoint + "/totp/start", { method: "POST", body: { password } });
        setEnrollment(result);
        return;
      } else {
        await api(endpoint + "/totp/" + action, { method: "POST", body: { password, code, ticket: enrollment?.ticket } });
      }
      await refresh();
      close();
      toast(revoking ? "令牌已撤销" : action === "enable" ? "已启用两步验证" : "已关闭两步验证");
    } catch (error) {
      setError(message(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={token ? "令牌已生成" : title} busy={busy} wide={creating} onClose={close}>
      {token ? (
        <div className="account-settings-form">
          <p>请现在复制令牌，关闭后无法再次查看。</p>
          <label>令牌<input readOnly value={token} onFocus={event => event.currentTarget.select()} /></label>
          <div className="account-settings-actions">
            <Button onClick={close}>完成</Button>
            <Button variant="primary" onClick={async () => {
              try { await navigator.clipboard.writeText(token); toast("已复制令牌"); }
              catch { setError("无法访问剪贴板，请手动复制。"); }
            }}>复制令牌</Button>
          </div>
          {error && <Alert>{error}</Alert>}
        </div>
      ) : (
        <form key={enrollment ? "verify-code" : "initial"} className="account-settings-form" onSubmit={submit}>
          {revoking && <p>撤销「{action.name}」后，使用它的脚本和应用将立即失去访问权限。</p>}
          {creating && (
            <>
              <div className="account-setting-fields">
                <label>令牌名称<input name="name" required maxLength={100} placeholder="例如：本地 CLI" /></label>
                <label>到期日期（UTC）<input name="expiresOn" type="date" required min={daysAfter(data.today, 1)}
                  max={daysAfter(data.today, data.maxDays)} defaultValue={daysAfter(data.today, Math.min(90, data.maxDays))} />
                  <small>最长 {data.maxDays} 天</small></label>
                <label>应用<select value={application} onChange={event => setApplication(event.target.value)}>
                  {Object.keys(data.applications).map(app => <option key={app}>{app}</option>)}
                </select></label>
                {data.tenantMode && <label>租户<select name="tenant" required defaultValue="">
                  <option value="" disabled>请选择</option>
                  {data.tenants.map(tenant => <option key={tenant.id} value={tenant.id}>{tenant.name}</option>)}
                </select></label>}
              </div>
              <fieldset key={application}><legend>权限范围</legend>
                {Object.entries(data.applications[application] ?? {}).map(([scope, label]) => (
                  <label key={scope} className="account-setting-scope"><input type="checkbox" name="scopes" value={scope} />
                    <span>{label} <code>{scope}</code></span></label>
                ))}
              </fieldset>
            </>
          )}
          {enrollment && (
            <div className="account-settings-qr">
              <p>在 Microsoft Authenticator 选择「添加账户 → 其他账户」，扫码后输入 App 显示的验证码。</p>
              <img src={"data:image/png;base64," + enrollment.qr} width={240} height={240} alt="身份验证器绑定二维码" />
              <details><summary>手动输入密钥</summary><code>{enrollment.secret}</code></details>
            </div>
          )}
          {!revoking && !enrollment &&
            <label>当前密码<input type="password" name="password" required autoComplete="current-password" /></label>}
          {(enrollment || action === "disable" || (creating && data.twoFactorEnabled)) &&
            <label>动态验证码<input name="code" inputMode="numeric" autoComplete="one-time-code" required pattern="[0-9]{6}" maxLength={6} /></label>}
          {error && <Alert>{error}</Alert>}
          <div className="account-settings-actions">
            <Button type="button" onClick={close} disabled={busy}>取消</Button>
            <Button type="submit" variant="primary" loading={busy}>{revoking ? "确认撤销" : creating ? "生成令牌" :
              action === "disable" ? "确认关闭" : enrollment ? "启用两步验证" : "继续"}</Button>
          </div>
        </form>
      )}
    </Modal>
  );
}
