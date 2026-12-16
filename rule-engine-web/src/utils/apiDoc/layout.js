export function renderResizeHandles() {
  return {
    nav: '<div class="resize-handle resize-handle-nav" data-resize="nav" role="separator" aria-orientation="vertical" aria-label="调整接口菜单宽度"></div>',
    runner: '<div class="resize-handle resize-handle-runner" data-resize="runner" role="separator" aria-orientation="vertical" aria-label="调整调试栏宽度"></div>'
  }
}

export function renderLayoutScript() {
  return `(function () {
  'use strict';
  var root = document.documentElement;
  var dragSide = '';

  function isCompact() { return window.matchMedia && window.matchMedia('(max-width: 1000px)').matches; }
  function setWidth(side, clientX) {
    if (side === 'nav') {
      var navWidth = Math.min(window.innerWidth * 0.2, Math.max(200, clientX));
      root.style.setProperty('--nav-width', navWidth + 'px');
    } else {
      var runnerWidth = Math.min(window.innerWidth * 0.4, Math.max(360, window.innerWidth - clientX));
      root.style.setProperty('--runner-width', runnerWidth + 'px');
    }
  }
  function stopDrag() {
    dragSide = '';
    document.body.classList.remove('is-resizing');
  }
  function markCurrent(link, current) {
    link.classList.toggle('active', current);
    if (current) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  function initializeNavigation() {
    var guide = document.getElementById('guide');
    var guideLink = document.querySelector('.guide-link');
    var topics = guide.querySelectorAll(':scope > section');
    var panels = Array.from(document.querySelectorAll('.endpoint-panel'));
    var buttons = document.querySelectorAll('[data-endpoint-nav]');
    var select = document.getElementById('runner-endpoint');
    var content = document.querySelector('.content');
    var back = guide.querySelector('[data-guide-back]');
    var initial = document.querySelector('.endpoint-panel.active') || document.getElementById('overview');
    var lastTarget = initial.closest('.endpoint-panel');
    var lastScroll = 0;

    function show(target, push, scroll) {
      var panel = target.closest('.endpoint-panel');
      var readingGuide = target.parentElement === guide && target.matches('section');
      if (!panel && !readingGuide) return;
      if (readingGuide && guide.hidden) lastScroll = content.scrollTop;
      if (panel) lastTarget = target;
      back.hidden = !lastTarget;
      guide.hidden = !readingGuide;
      topics.forEach(function (topic) { topic.hidden = topic !== target; });
      guide.querySelectorAll('.guide-tabs a').forEach(function (link) {
        markCurrent(link, link.hash === '#' + target.id);
      });
      markCurrent(guideLink, readingGuide);
      panels.forEach(function (item) { item.classList.toggle('active', item === panel); });
      buttons.forEach(function (button) {
        markCurrent(button, !!panel && button.dataset.endpointNav === panel.dataset.endpointValue);
      });
      if (panel && select.value !== panel.dataset.endpointValue) {
        select.value = panel.dataset.endpointValue;
        select.dispatchEvent(new Event('change', { bubbles: true }));
      }
      var hash = '#' + encodeURIComponent(target.id);
      if (push && location.hash !== hash) history.pushState(null, '', hash);
      if (scroll) (readingGuide ? guide : target).scrollIntoView({ block: 'start' });
    }
    function activateEndpoint(value, scroll) {
      var panel = panels.find(function (item) { return item.dataset.endpointValue === String(value); });
      if (panel) show(panel, true, scroll);
    }
    function readLocation() {
      var target;
      try { target = document.getElementById(decodeURIComponent(location.hash.slice(1))); } catch { /* 非法片段回到首页 */ }
      if (!target || !target.matches('#guide > section, .endpoint-panel, .open-api-documentation')) {
        target = initial;
      }
      show(target, false, !!location.hash);
    }
    document.addEventListener('click', function (event) {
      var link = event.target.closest('.guide-link, .content a[href^="#"]');
      if (!link || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
      var target = document.getElementById(decodeURIComponent(link.hash.slice(1)));
      if (!target) return;
      event.preventDefault();
      show(target, true, true);
    });
    buttons.forEach(function (button) {
      button.addEventListener('click', function () { activateEndpoint(button.dataset.endpointNav, true); });
    });
    back.addEventListener('click', function () {
      show(lastTarget, true, true);
      content.scrollTop = lastScroll;
    });
    select.addEventListener('change', function () {
      var active = document.querySelector('.endpoint-panel.active');
      if (!active || active.dataset.endpointValue !== select.value) activateEndpoint(select.value, true);
    });
    window.addEventListener('hashchange', readLocation);
    readLocation();
    window.ApiDocLayout = { activateEndpoint: activateEndpoint };
  }
  function initialize() {
    document.querySelectorAll('[data-resize]').forEach(function (handle) {
      handle.addEventListener('pointerdown', function (event) {
        if (isCompact()) return;
        dragSide = handle.getAttribute('data-resize');
        document.body.classList.add('is-resizing');
        if (handle.setPointerCapture) handle.setPointerCapture(event.pointerId);
        event.preventDefault();
      });
      handle.addEventListener('dblclick', function () {
        var side = handle.getAttribute('data-resize');
        setWidth(side, side === 'nav' ? 256 : window.innerWidth - 440);
      });
    });
    window.addEventListener('pointermove', function (event) { if (dragSide) setWidth(dragSide, event.clientX); });
    window.addEventListener('pointerup', stopDrag);
    window.addEventListener('pointercancel', stopDrag);
    initializeNavigation();
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', initialize); else initialize();
}());`
}
