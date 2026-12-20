import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'

// Each frontend runs its own entry script with its own locked Vue install.
const { babelParse, walk } = createRequire(process.argv[1])('vue/compiler-sfc')

export function checkLiveDictionary(english, demoOnly, { vendorName } = {}) {
  // Render functions can retain a Chinese key even when its translation was tree-shaken.
  const liveLabels = new Set(Object.values(english))
  const excluded = new Set([...Object.keys(demoOnly), ...Object.values(demoOnly).filter(text => !liveLabels.has(text))])
  assert.ok(excluded.size, 'Missing demo dictionary')
  const assets = process.argv[2] ?? 'dist/assets'
  const chunks = readdirSync(assets, { recursive: true }).filter(file => file.endsWith('.js'))
  assert.ok(chunks.length, 'Missing live JavaScript bundles')
  for (const chunk of chunks) {
    const code = readFileSync(join(assets, chunk), 'utf8')
    function check(text, compared = false) {
      if (compared && text === vendorName) return
      if (excluded.has(text)) assert.fail(`${chunk} includes demo copy: ${text}`)
    }
    walk(babelParse(code, { sourceType: 'module' }), {
      enter(node, parent) {
        const compared = parent?.operator === '===' && parent.right === node
        if (node.type === 'StringLiteral' || node.type === 'DirectiveLiteral') check(node.value, compared)
        if (node.type === 'TemplateLiteral') {
          for (const part of node.quasis) check(part.value.cooked, compared && !node.expressions.length)
        }
        if (node.type === 'Identifier' && parent.type === 'ObjectProperty' && parent.key === node) check(node.name)
      },
    })
  }
}
