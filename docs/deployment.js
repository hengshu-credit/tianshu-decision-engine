(() => {
  const body = document.body
  const progress = document.querySelector('.reading-progress span')
  const backToTop = document.querySelector('#back-to-top')
  const themeToggle = document.querySelector('#theme-toggle')
  const search = document.querySelector('#manual-search')
  const sections = [...document.querySelectorAll('.deployment-section')]
  const tocLinks = [...document.querySelectorAll('#toc a')]
  const planner = document.getElementById('deployment-selector')
  const frame = planner?.querySelector('iframe')

  const updateScrollState = () => {
    const scrollable = document.documentElement.scrollHeight - window.innerHeight
    progress.style.width = `${scrollable > 0 ? (window.scrollY / scrollable) * 100 : 0}%`
    const bounds = frame?.getBoundingClientRect()
    const coversForm = bounds && bounds.bottom > window.innerHeight - 72 && bounds.right > window.innerWidth - 76
    backToTop.classList.toggle('visible', window.scrollY > 520 && !coversForm)
    const current = sections.reduce((active, section) => (
      section.getBoundingClientRect().top <= 150 ? section.id : active
    ), sections[0]?.id)
    tocLinks.forEach(link => link.classList.toggle('active', link.getAttribute('href') === `#${current}`))
  }

  // file: 页面没有稳定的源，只向当前清单窗口传递主题，不交换文件名或配置。
  const syncPlannerTheme = () => frame?.contentWindow?.postMessage({
    type: 'deployment-selector-theme', dark: body.classList.contains('dark')
  }, location.protocol === 'file:' ? '*' : location.origin)

  if (frame) {
    frame.addEventListener('load', syncPlannerTheme)
    if (location.protocol === 'file:') {
      // Chromium 会把 file: 下的相邻页面视为不同来源，直接点击 download 会替换手册。
      planner.querySelector('a[download]').addEventListener('click', event => {
        event.preventDefault()
        frame.contentWindow.postMessage({ type: 'deployment-selector-download' }, '*')
      })
    }
    window.addEventListener('message', event => {
      if (event.source !== frame.contentWindow || event.data?.type !== 'deployment-selector-height') return
      if (location.protocol !== 'file:' && event.origin !== location.origin) return
      const height = event.data.height
      if (!Number.isSafeInteger(height) || height < 1 || height > 50000) return
      frame.style.height = height + 'px'
      updateScrollState()
    })
  }

  const updateThemeLabel = () => {
    syncPlannerTheme()
    themeToggle.textContent = body.classList.contains('dark') ? '☾' : '☼'
  }

  const filterSections = query => {
    const normalized = query.trim().toLowerCase()
    sections.forEach(section => {
      section.hidden = Boolean(normalized && !`${section.textContent} ${section.dataset.search || ''}`.toLowerCase().includes(normalized))
    })
    updateScrollState()
  }

  const jumpToTarget = target => {
    if (target === planner) planner.querySelector('details').open = true
    const targetTop = target.getBoundingClientRect().top + window.scrollY
    const scrollMargin = Number.parseFloat(window.getComputedStyle(target).scrollMarginTop) || 0
    const previousScrollBehavior = document.documentElement.style.scrollBehavior
    document.documentElement.style.scrollBehavior = 'auto'
    window.scrollTo(0, Math.max(0, targetTop - scrollMargin))
    document.documentElement.style.scrollBehavior = previousScrollBehavior
  }

  const scrollToHash = () => {
    const targetId = window.location.hash.slice(1)
    if (!targetId) return
    const target = document.getElementById(targetId)
    if (target) jumpToTarget(target)
  }

  window.addEventListener('scroll', updateScrollState, { passive: true })
  window.addEventListener('resize', updateScrollState)
  backToTop.addEventListener('click', () => window.scrollTo({ top: 0, behavior: 'smooth' }))
  themeToggle.addEventListener('click', () => {
    body.classList.toggle('dark')
    localStorage.setItem('tianshu-manual-theme', body.classList.contains('dark') ? 'dark' : 'light')
    updateThemeLabel()
  })
  search?.addEventListener('input', event => filterSections(event.target.value))
  document.querySelectorAll('#toc a, a[href="#deployment-selector"]').forEach(link => {
    link.addEventListener('click', event => {
      const href = link.getAttribute('href')
      const target = href ? document.querySelector(href) : null
      if (!target) return
      event.preventDefault()
      jumpToTarget(target)
      window.history.replaceState(null, '', href)
      updateScrollState()
    })
  })
  window.addEventListener('hashchange', scrollToHash)
  document.addEventListener('keydown', event => {
    if (search && event.key === '/' && document.activeElement !== search) {
      event.preventDefault()
      search.focus()
    }
    if (search && event.key === 'Escape' && document.activeElement === search) {
      search.value = ''
      filterSections('')
      search.blur()
    }
  })

  if (localStorage.getItem('tianshu-manual-theme') === 'dark') body.classList.add('dark')
  updateThemeLabel()
  updateScrollState()
  window.requestAnimationFrame(scrollToHash)
})()
