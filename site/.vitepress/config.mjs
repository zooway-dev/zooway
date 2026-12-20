import { defineConfig } from 'vitepress'
import { base, chapters, repo } from '../paths.mjs'

const CONTACT_EMAIL = 'mailto:roamingchou@gmail.com'

function edition(zh) {
  const root = zh ? '/zh/' : '/'
  const demo = zh ? '在线体验' : 'Live Demo'
  const support = zh ? '支持与反馈' : 'Support'
  const apps = [
    { text: zh ? '租户门户' : 'Tenant portal', link: '/demo/portal/', target: '_blank' },
    { text: zh ? '运营后台' : 'Admin console', link: '/demo/control/', target: '_blank' },
  ]
  const community = [
    { text: zh ? '提交 Issue' : 'Report an issue', link: repo + '/issues', target: '_blank' },
    { text: zh ? '社区讨论' : 'Discussions', link: repo + '/discussions', target: '_blank' },
    { text: zh ? '定制与部署咨询' : 'Consulting & setup', link: CONTACT_EMAIL, target: '_self' },
  ]
  return {
    label: zh ? '简体中文' : 'English',
    lang: zh ? 'zh-CN' : 'en',
    link: root,
    description: zh
      ? '高性能、可逐笔核账的开源 AI 网关使用手册：部署、接入、对账与运维参考。'
      : 'Documentation for Zooway, a self-hosted AI gateway with multi-provider routing and auditable billing.',
    themeConfig: {
      nav: [
        { text: zh ? '使用手册' : 'Guides', link: root },
        { text: demo, items: apps },
        { text: support, items: community },
      ],
      sidebar: [
        {
          text: zh ? '文档指南' : 'Guides',
          items: chapters.map(([slug, en, cn]) => ({ text: zh ? cn : en, link: root + slug })),
        },
        { text: demo, items: apps },
        { text: support, items: community },
      ],
      outline: { level: [2, 3], label: zh ? '本页内容' : 'On this page' },
      ...(zh && {
        docFooter: { prev: '上一页', next: '下一页' },
        returnToTopLabel: '返回顶部',
        sidebarMenuLabel: '菜单',
        darkModeSwitchLabel: '外观',
        langMenuLabel: '切换语言',
        lightModeSwitchTitle: '切换到浅色模式',
        darkModeSwitchTitle: '切换到深色模式',
      }),
    },
  }
}

export default defineConfig({
  title: 'Zooway',
  base,
  srcDir: '.guides',
  outDir: 'dist',
  head: [['link', { rel: 'icon', href: base + 'illustrations/zooway-logo.svg' }]],
  locales: { root: edition(false), zh: edition(true) },
  themeConfig: {
    logo: { light: '/illustrations/zooway-logo.svg', dark: '/illustrations/zooway-logo-dark.svg' },
    socialLinks: [{ icon: 'github', link: repo }],
    search: {
      provider: 'local',
      options: {
        locales: {
          zh: {
            translations: {
              button: { buttonText: '搜索文档', buttonAriaLabel: '搜索文档' },
              modal: {
                noResultsText: '没有找到相关内容',
                resetButtonTitle: '清除搜索',
                displayDetails: '显示详情',
                backButtonTitle: '关闭搜索',
                footer: { selectText: '选择', navigateText: '切换', closeText: '关闭' },
              },
            },
          },
        },
      },
    },
  },
})
