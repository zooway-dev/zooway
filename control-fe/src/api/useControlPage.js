import { ref } from 'vue'

export function useControlPage(fetchPage, onError) {
  const items = ref([])
  const total = ref(0)
  const loading = ref(false)
  let sequence = 0

  async function load() {
    const current = ++sequence
    loading.value = true
    try {
      const result = await fetchPage()
      if (current !== sequence) return
      items.value = result.items
      total.value = result.total
    } catch (error) {
      if (current !== sequence) return
      items.value = []
      total.value = 0
      onError(error)
    } finally {
      if (current === sequence) loading.value = false
    }
  }

  return { items, total, loading, load }
}
