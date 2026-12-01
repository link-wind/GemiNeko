import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api'
import { CalendarIcon, SparklesIcon } from '../components/Icons'
import { useToast } from '../components/Toast'
import BrandLogo from '../components/ui/BrandLogo'
import { BRAND_NAME, BRAND_NAME_ZH } from '../lib/brand'

interface SeoStats {
  animeCount: number
  mangaCount: number
  calendarCount: number
}

const FAQS = [
  {
    q: 'GemiNeko（杰米猫）是什么网站？',
    a: 'GemiNeko（杰米猫）是一个简洁、无广告的二次元番剧与漫画空间，提供每周新番放送时刻表、标准 .ics 日历订阅、按日漫/国漫/韩漫/欧美分区的 Bangumi 与 AniList 融合口碑索引，以及番剧与漫画双空间跨设备进度同步。',
  },
  {
    q: '如何把每周新番时刻表订阅到 iPhone、Mac 或 Google 日历？',
    a: '复制下方公开日历订阅地址，在 iPhone「设置 → 日历 → 账户 → 添加账户 → 其他 → 添加已订阅的日历」粘贴保存即可；Mac 日历通过「文件 → 新建日历订阅」添加，Google 日历通过「其他日历 → 通过网址添加」导入。登录后还可在时刻表页导出只含个人在追番剧的专属日历。',
  },
  {
    q: '番剧和漫画的高分榜单是如何排序的？',
    a: '站点聚合 Bangumi 与 AniList 的公开评分与评分人数，采用贝叶斯加权平滑公式，避免极少数打分虚高，并严格区分日漫、国漫、韩漫与欧美地区，让排行榜与评分筛选更贴近真实口碑。',
  },
  {
    q: '不登录可以使用吗？注册账号有什么额外功能？',
    a: '访客无需登录即可浏览首页推荐、每周新番时刻表、番剧与漫画索引、高分地区排行榜与全站搜索。注册并验证邮箱登录后，可跨设备自动同步观看秒数、漫画阅读页码、追番书架与浏览足迹。',
  },
  {
    q: '播放器与阅读器有哪些体验亮点？',
    a: '影院式播放页支持多线路秒切、快捷键操控、自动续播与浏览器端视频实时超清增强；漫画阅读器支持跨源去重目录、自动下一话与桌面/移动端沉浸式浮层自动隐藏。',
  },
  {
    q: '站点有弹窗广告或第三方追踪吗？',
    a: '没有。GemiNeko 坚持零弹窗广告与简洁清净的界面，支持亮暗双主题自动适配。',
  },
]

export default function About() {
  const { showToast } = useToast()
  const [stats, setStats] = useState<SeoStats | null>(null)
  const icsUrl = typeof window !== 'undefined'
    ? `${window.location.origin}/api/v1/calendar/ics`
    : 'https://gemineko.top/api/v1/calendar/ics'

  useEffect(() => {
    void api.get<SeoStats>('/api/v1/seo/stats')
      .then(setStats)
      .catch(() => setStats(null))
  }, [])

  async function copyIcsUrl() {
    try {
      await navigator.clipboard.writeText(icsUrl)
      showToast('已复制 .ics 新番日历订阅链接', 'success')
    } catch {
      showToast('请手动复制上方链接', 'info')
    }
  }

  return (
    <main className="page seo-hub-page">
      <section className="seo-hub-hero about-hero">
        <div className="about-hero-brand">
          <BrandLogo size={56} />
          <div>
            <div className="seo-hub-eyebrow">
              <SparklesIcon size={14} />
              <span>{BRAND_NAME}（{BRAND_NAME_ZH}）· 站点说明与使用指南</span>
            </div>
            <h1>关于 {BRAND_NAME} 与每周新番日历订阅指南</h1>
          </div>
        </div>
        <p className="muted">
          {BRAND_NAME}（{BRAND_NAME_ZH}）是一个无广告的番剧追更、每周新番时刻表与跨源漫画阅读空间，结合 Bangumi 与 AniList 口碑评分、地区分级排行榜与多设备进度同步，专注纯粹的内容发现与观看阅读体验。
        </p>

        {stats && (
          <div className="about-stat-grid tabular-nums">
            <div className="about-stat-card">
              <strong>{stats.animeCount.toLocaleString()}</strong>
              <span>番剧动画目录</span>
            </div>
            <div className="about-stat-card">
              <strong>{stats.mangaCount.toLocaleString()}</strong>
              <span>去重漫画目录</span>
            </div>
            <div className="about-stat-card">
              <strong>{stats.calendarCount.toLocaleString()}</strong>
              <span>本季在播新番</span>
            </div>
          </div>
        )}
      </section>

      <section className="card about-section">
        <div className="about-section-head">
          <h2><CalendarIcon size={18} /> 每周新番时刻表 .ics 日历订阅教程</h2>
          <Link to="/schedule" className="ghost pill">打开新番时刻表 →</Link>
        </div>
        <p className="muted">
          GemiNeko 提供标准 RFC 5545 <code>.ics</code> 订阅地址，可自动同步每周更新的当季新番到你的手机或电脑系统日历：
        </p>
        <div className="about-ics-box">
          <code>{icsUrl}</code>
          <button type="button" className="pill" onClick={() => void copyIcsUrl()}>复制订阅链接</button>
        </div>
        <ol className="about-steps">
          <li><strong>iPhone / iPad：</strong>进入「设置 → 日历 → 账户 → 添加账户 → 其他 → 添加已订阅的日历」，粘贴上方链接保存。</li>
          <li><strong>macOS 日历：</strong>打开系统「日历」应用，顶部菜单选择「文件 → 新建日历订阅」，粘贴链接并设置每天自动更新。</li>
          <li><strong>Google 日历 / Android：</strong>在网页版左侧「其他日历」点击「+ → 通过网址添加」，粘贴链接后手机端自动同步。</li>
          <li><strong>仅看个人在追番剧：</strong>登录后前往 <Link to="/schedule">新番时刻表</Link> 页面可直接获取仅包含自己收藏的专属 <code>?onlyMine=true</code> 日历。</li>
        </ol>
      </section>

      <section className="card about-section">
        <h2>高分口碑专题排行榜</h2>
        <div className="seo-rank-tabs">
          <Link to="/top/anime-jp" className="seo-rank-tab">高分日本动画榜</Link>
          <Link to="/top/anime-cn" className="seo-rank-tab">高分国产动画榜</Link>
          <Link to="/top/manga-jp" className="seo-rank-tab">高分日漫榜</Link>
          <Link to="/top/manga-cn" className="seo-rank-tab">高分国漫榜</Link>
          <Link to="/top/manga-kr" className="seo-rank-tab">高分韩漫榜</Link>
        </div>
      </section>

      <section className="card about-section">
        <h2>常见问答（FAQ）</h2>
        <div className="about-faq-list">
          {FAQS.map(item => (
            <article key={item.q} className="about-faq-item">
              <h3>{item.q}</h3>
              <p>{item.a}</p>
            </article>
          ))}
        </div>
      </section>
    </main>
  )
}
