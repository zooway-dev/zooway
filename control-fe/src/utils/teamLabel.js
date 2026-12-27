import { tr } from '../i18n/index.js'

// A customer may deliberately use the same name as the built-in team.
export function teamLabel(team) {
  return team?.diagnostic === true ? tr('系统诊断团队') : team?.name ?? ''
}

export function explicitDiagnostics(team) {
  return team?.diagnostic === true && team.diagnosticAutoGrant === false
}

export function internalDepartmentLimits() {
  return tr('内部部门不计对客应收，无金额上限。请为 API Key 限制每分钟请求数（RPM）和 Token 数（TPM），防止用量失控。如需限制未结清金额，请创建商业后付团队并设置授信上限。')
}
