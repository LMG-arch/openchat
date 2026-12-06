/**
 * 星语桌面客户端（web/console/public/app/*.js）静态 AST 安全与质量检查器（D-A-548 / CK-08）。
 *
 * 基于已锁定的 @babel/parser 完整解析 ES Module AST，不引入外部网络依赖，覆盖 8 项硬规则：
 *   FE-01: ES Module 语法必须无错可解析
 *   FE-02: 禁止动态代码执行（eval / new Function / setTimeout(string) / setInterval(string)）
 *   FE-03: 禁止危险 DOM 注入 API（document.write / writeln / insertAdjacentHTML / outerHTML）
 *   FE-04: 禁止在 HTML 模板字面量中写入内联 on* 事件属性或 javascript: 伪协议
 *   FE-05: 禁止 debugger / with / var 及对象字面量重复静态属性键
 *   FE-06: 禁止无保护弱相等 == / !=（允许与 null 比较）
 *   FE-07: 禁止阻塞式 window.alert / confirm / prompt 对话框
 *   FE-08: 禁止硬编码外部 CDN 脚本或样式表（守住零外链全离线可用约束）
 *
 * 用法：
 *   node web/console/scripts/lint-public-app.mjs [targetDir]
 */

import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const require = createRequire(import.meta.url)

let babelParser = null
try {
  babelParser = require('@babel/parser')
} catch {
  // 允许从任意拷贝位置运行时回退到仓库内置 node_modules
  const fallback = path.resolve(__dirname, '../node_modules/@babel/parser')
  if (fs.existsSync(fallback)) {
    babelParser = require(fallback)
  }
}

const DEFAULT_TARGET = path.resolve(__dirname, '../public/app')
const targetDir = path.resolve(process.argv[2] || DEFAULT_TARGET)

const INLINE_EVENT_RE = /<[a-z][^>]*\son(?:click|error|load|mouseover|mouseenter|focus|blur|input|change|submit)\s*=/i
const JS_PROTO_RE = /\bhref\s*=\s*["']\s*javascript:/i
const EXTERNAL_CDN_RE = /<(?:script|link)\b[^>]*(?:src|href)\s*=\s*["']https?:\/\//i

function getStaticPropName(node) {
  if (!node || node.computed) return null
  if (node.key?.type === 'Identifier') return node.key.name
  if (node.key?.type === 'StringLiteral') return node.key.value
  if (node.key?.type === 'NumericLiteral') return String(node.key.value)
  return null
}

function walkAst(node, visitor) {
  if (!node || typeof node !== 'object') return
  visitor(node)
  for (const key of Object.keys(node)) {
    if (key === 'loc' || key === 'start' || key === 'end' || key === 'extra') continue
    const val = node[key]
    if (Array.isArray(val)) {
      for (const item of val) {
        if (item && typeof item.type === 'string') walkAst(item, visitor)
      }
    } else if (val && typeof val.type === 'string') {
      walkAst(val, visitor)
    }
  }
}

function lintFile(filePath, relPath) {
  const code = fs.readFileSync(filePath, 'utf8')
  const findings = []
  const report = (rule, loc, message) => {
    const line = loc?.start?.line ?? 1
    const col = (loc?.start?.column ?? 0) + 1
    findings.push({ file: relPath, line, col, rule, message })
  }

  let ast
  if (!babelParser) {
    report('FE-01', null, '缺少 @babel/parser 依赖，请先在 web/console 目录执行 npm ci')
    return findings
  }

  try {
    ast = babelParser.parse(code, {
      sourceType: 'module',
      errorRecovery: false,
      plugins: ['importAttributes'],
    })
  } catch (err) {
    report('FE-01', { start: err.loc || { line: 1, column: 0 } }, `ES Module 语法错误：${err.message}`)
    return findings
  }

  walkAst(ast, (node) => {
    // FE-02: 动态代码执行
    if (node.type === 'CallExpression') {
      if (node.callee.type === 'Identifier' && node.callee.name === 'eval') {
        report('FE-02', node.loc, '禁止调用 eval()')
      }
      if (
        node.callee.type === 'Identifier' &&
        (node.callee.name === 'setTimeout' || node.callee.name === 'setInterval') &&
        node.arguments[0] &&
        (node.arguments[0].type === 'StringLiteral' || node.arguments[0].type === 'TemplateLiteral')
      ) {
        report('FE-02', node.loc, `禁止向 ${node.callee.name} 传入字符串代码`)
      }
      // FE-03: 危险 DOM API
      if (node.callee.type === 'MemberExpression' && !node.callee.computed && node.callee.property.type === 'Identifier') {
        const prop = node.callee.property.name
        if (prop === 'write' || prop === 'writeln') {
          if (node.callee.object.type === 'Identifier' && node.callee.object.name === 'document') {
            report('FE-03', node.loc, `禁止调用 document.${prop}()`)
          }
        }
        if (prop === 'insertAdjacentHTML') {
          report('FE-03', node.loc, '禁止调用 insertAdjacentHTML()')
        }
      }
      // FE-07: 阻塞原生弹窗
      if (node.callee.type === 'Identifier' && ['alert', 'confirm', 'prompt'].includes(node.callee.name)) {
        report('FE-07', node.loc, `禁止调用阻塞对话框 ${node.callee.name}()`)
      }
      if (
        node.callee.type === 'MemberExpression' &&
        !node.callee.computed &&
        node.callee.object.type === 'Identifier' &&
        node.callee.object.name === 'window' &&
        node.callee.property.type === 'Identifier' &&
        ['alert', 'confirm', 'prompt'].includes(node.callee.property.name)
      ) {
        report('FE-07', node.loc, `禁止调用阻塞对话框 window.${node.callee.property.name}()`)
      }
    }

    if (node.type === 'NewExpression' && node.callee.type === 'Identifier' && node.callee.name === 'Function') {
      report('FE-02', node.loc, '禁止使用 new Function() 动态构造可执行代码')
    }

    if (
      node.type === 'AssignmentExpression' &&
      node.left.type === 'MemberExpression' &&
      !node.left.computed &&
      node.left.property.type === 'Identifier' &&
      node.left.property.name === 'outerHTML'
    ) {
      report('FE-03', node.loc, '禁止直接写入 outerHTML')
    }

    // FE-04 & FE-08: 模板字符串与字面量内联事件 / 伪协议 / 外链 CDN
    if (node.type === 'TemplateElement' || node.type === 'StringLiteral') {
      const rawText = node.type === 'TemplateElement' ? node.value.raw : node.value
      if (typeof rawText === 'string') {
        if (INLINE_EVENT_RE.test(rawText)) {
          report('FE-04', node.loc, '禁止在 HTML 字符串中使用内联 on* 事件属性')
        }
        if (JS_PROTO_RE.test(rawText)) {
          report('FE-04', node.loc, '禁止在 href 中使用 javascript: 伪协议')
        }
        if (EXTERNAL_CDN_RE.test(rawText)) {
          report('FE-08', node.loc, '禁止硬编码外部 CDN 脚本或样式表')
        }
      }
    }

    // FE-05: debugger / with / var / 对象重复键
    if (node.type === 'DebuggerStatement') {
      report('FE-05', node.loc, '禁止保留 debugger 语句')
    }
    if (node.type === 'WithStatement') {
      report('FE-05', node.loc, '禁止使用 with 语句')
    }
    if (node.type === 'VariableDeclaration' && node.kind === 'var') {
      report('FE-05', node.loc, '禁止使用 var 声明变量，请改用 const 或 let')
    }
    if (node.type === 'ObjectExpression') {
      const seen = new Set()
      for (const prop of node.properties) {
        if (prop.type === 'ObjectProperty' || prop.type === 'ObjectMethod') {
          const kind = prop.kind || 'init'
          const name = getStaticPropName(prop)
          if (name !== null) {
            const key = `${kind}:${name}`
            if (seen.has(key)) {
              report('FE-05', prop.loc, `对象字面量存在重复属性键 '${name}'`)
            }
            seen.add(key)
          }
        }
      }
    }

    // FE-06: 禁止无保护弱相等（允许 == null / != null）
    if (node.type === 'BinaryExpression' && (node.operator === '==' || node.operator === '!=')) {
      const isNullCheck = node.left.type === 'NullLiteral' || node.right.type === 'NullLiteral'
      if (!isNullCheck) {
        report('FE-06', node.loc, `禁止使用弱相等 '${node.operator}'，请改用 '${node.operator}='`)
      }
    }
  })

  return findings
}

if (!fs.existsSync(targetDir) || !fs.statSync(targetDir).isDirectory()) {
  console.error(`frontend AST lint: 目标目录不存在：${targetDir}`)
  process.exit(1)
}

const files = fs
  .readdirSync(targetDir)
  .filter((name) => name.endsWith('.js') || name.endsWith('.mjs'))
  .sort()

if (files.length === 0) {
  console.error(`frontend AST lint: 未找到任何前端 JS 文件：${targetDir}`)
  process.exit(1)
}

const allFindings = []
for (const name of files) {
  const full = path.join(targetDir, name)
  allFindings.push(...lintFile(full, name))
}

if (allFindings.length > 0) {
  console.log(`frontend AST lint: FAILED (${allFindings.length} issue(s) across ${files.length} file(s))`)
  for (const item of allFindings) {
    console.log(`  - [${item.rule}] ${item.file}:${item.line}:${item.col}: ${item.message}`)
  }
  process.exit(1)
}

console.log(`frontend AST lint: OK (${files.length} file(s), 8 AST/security rules clean)`)
