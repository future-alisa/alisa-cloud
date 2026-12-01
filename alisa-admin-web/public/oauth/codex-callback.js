const callback = new URL(window.location.href);
window.history.replaceState(null, "", callback.pathname);

const status = document.querySelector("#status");
const code = callback.searchParams.getAll("code");
const state = callback.searchParams.getAll("state");
const valid =
  !callback.searchParams.has("error") &&
  code.length === 1 &&
  state.length === 1 &&
  /^[A-Za-z0-9._~+\/=-]{1,2048}$/.test(code[0]) &&
  /^[A-Za-z0-9._~-]{16,256}$/.test(state[0]);

if (valid) {
  callback.hash = "";
  callback.search = new URLSearchParams({ code: code[0], state: state[0] });
  document.querySelector("#response").value = callback.href;
  document.querySelector("#response-label").hidden = false;
  status.textContent = "请将授权响应复制到发起授权的客户端，然后关闭此页面。";
} else {
  status.textContent = "授权被拒绝或响应无效。请从客户端重新发起授权。";
}
