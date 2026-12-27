import { computed, ref, watch } from 'vue'
import { tr } from '../i18n/index.js'
import { defaultSiteNavigation, navigationKey, readNavigation, readSiteNavigation, siteNavigationKey } from './navigation.js'

function layout(value) {
  const result = { pins: [...(value?.pins || [])], hidden: [...(value?.hidden || [])], folds: { ...value?.folds } }
  if (value?.packages) result.packages = { ...value.packages }
  return result
}

function personalLayout(value) {
  return { packages: undefined, ...layout(value), customPins: Array.isArray(value?.pins), customHidden: Array.isArray(value?.hidden),
    customFolds: value?.folds != null }
}

function personalFields(value) {
  const result = layout(value)
  if (!value.customPins) delete result.pins
  if (!value.customHidden) delete result.hidden
  // An explicit empty map from another device must survive an unrelated edit.
  if (!value.customFolds && !Object.keys(result.folds).length) delete result.folds
  return result
}

// Only fields edited here are retried after a conflict. Fold changes in unrelated groups also survive.
export function navigationPatch(before, draft, latest = before) {
  const body = { revision: latest.revision }
  const reset = []
  for (const key of ['pins', 'hidden', 'folds', 'packages']) {
    if (JSON.stringify(before[key]) === JSON.stringify(draft[key])) continue
    if (!Object.hasOwn(draft, key)) {
      reset.push(key)
    } else if ((key === 'folds' || key === 'packages') && Object.keys(draft[key]).length) {
      const next = { ...latest[key] }
      for (const [id, value] of Object.entries(draft[key])) {
        if (before[key]?.[id] !== value) next[id] = value
      }
      body[key] = next
    } else {
      body[key] = draft[key]
    }
  }
  if (reset.length) body.resetFields = reset
  return body
}

function newEdit(confirmed) {
  return { confirmed, saving: false, queued: false, error: '', latest: null, saved: false, importing: false }
}

export function useNavigation(session, api, location, notify) {
  const preferenceKey = computed(() => navigationKey(location, session))
  const siteNavKey = computed(() => siteNavigationKey(location, session))
  const preferences = ref({})
  const siteNavDefaults = ref(defaultSiteNavigation())
  const navSync = ref({})
  const legacy = ref(null)
  const demo = () => session.mode === 'demo'

  function apply(scope, value) {
    if (scope === 'site') siteNavDefaults.value = layout(value)
    else Object.assign(preferences.value, personalLayout(value))
  }

  function initialize() {
    const local = readNavigation(preferenceKey.value)
    const site = session.signedIn && !demo() ? session.navigationDefaults : null
    const mine = preferenceKey.value && site ? session.navigationPreferences : null
    navSync.value = { personal: newEdit(mine), site: newEdit(site) }
    legacy.value = !demo() && Object.keys(personalFields(local)).length ? personalFields(local) : null
    preferences.value = demo() ? local : { ...local, ...personalLayout(mine) }
    siteNavDefaults.value = demo() ? readSiteNavigation(siteNavKey.value) : layout(site)
  }

  watch([preferenceKey, siteNavKey, () => session.signedIn, () => session.accountsToken, () => session.catalogToken],
    initialize, { immediate: true, flush: 'sync' })

  function onSession(scope, value) {
    if (!value || demo() || !session.signedIn) return
    const edit = navSync.value[scope]
    if (edit.saving) return
    if (edit.error) {
      edit.latest = value
      return
    }
    if (value.revision === edit.confirmed?.revision) return
    edit.confirmed = value
    edit.saved = false
    apply(scope, value)
  }

  watch(() => session.navigationDefaults && session.navigationPreferences, v => onSession('personal', v), { flush: 'sync' })
  watch(() => session.navigationDefaults, v => onSession('site', v), { flush: 'sync' })

  function persistDeviceState() {
    if (!preferenceKey.value) return
    const { collapsed, later, paused, seen } = preferences.value
    // Keep the old browser-only preferences until their owner explicitly imports them.
    const local = demo() ? preferences.value : { collapsed, later, paused, seen, ...legacy.value }
    if (!demo() && legacy.value?.pins) local.customPins = true
    if (!demo() && legacy.value?.hidden) local.customHidden = true
    try { localStorage.setItem(preferenceKey.value, JSON.stringify(local)) } catch { /* Private browsing. */ }
  }

  watch(preferences, persistDeviceState, { deep: true })
  watch(siteNavDefaults, value => {
    if (!demo() || !siteNavKey.value) return
    try { localStorage.setItem(siteNavKey.value, JSON.stringify(value)) } catch { /* Private browsing. */ }
  }, { deep: true })

  function accept(scope, edit, value, saved) {
    if (edit.importing && saved) {
      legacy.value = null
      persistDeviceState()
    }
    Object.assign(edit, newEdit(value), { saved })
    apply(scope, value)
  }

  async function readLatest(scope, edit = navSync.value[scope]) {
    if (edit.saving || demo()) return
    edit.saving = true
    try {
      const latest = await api.requestNavigation(scope)
      if (!latest || navSync.value[scope] !== edit) return
      if (edit.error && edit.confirmed) edit.latest = latest
      else accept(scope, edit, latest, false)
    } catch (error) {
      edit.error = error.message || tr('未能确认导航设置，请重新读取。')
    } finally {
      edit.saving = false
    }
  }

  async function saveNavigation(scope, retry = false) {
    const edit = navSync.value[scope]
    if (demo() || !edit.confirmed || !session.userId) return
    if (edit.saving) {
      edit.queued = true
      return
    }
    if (edit.error && (!retry || !edit.latest)) return
    const draft = scope === 'site' ? layout(siteNavDefaults.value) : personalFields(preferences.value)
    const body = navigationPatch(edit.confirmed, draft, edit.latest || edit.confirmed)
    if (Object.keys(body).length === 1) {
      accept(scope, edit, edit.latest || edit.confirmed, edit.importing)
      return
    }
    edit.saving = true
    edit.queued = false
    edit.saved = false
    edit.latest = null
    edit.error = ''
    try {
      const saved = await api.requestNavigation(scope, body)
      if (!saved || navSync.value[scope] !== edit) return
      if (!edit.queued) accept(scope, edit, saved, true)
      else edit.confirmed = saved
    } catch (error) {
      if (navSync.value[scope] !== edit) return
      edit.error = error.message || tr('未能确认导航设置，请重新读取。')
      notify(tr('导航更改尚未确认，请到「导航管理」核对。'), 'warn')
    } finally {
      edit.saving = false
    }
    if (edit.error) await readLatest(scope, edit)
    else if (edit.queued) await saveNavigation(scope)
  }

  function discardNavigation(scope) {
    const edit = navSync.value[scope]
    if (!edit.saving && edit.latest) accept(scope, edit, edit.latest, false)
  }

  return { preferenceKey, siteNavKey, preferences, siteNavDefaults, navSync, legacy,
    saveNavigation, readLatest, discardNavigation }
}
