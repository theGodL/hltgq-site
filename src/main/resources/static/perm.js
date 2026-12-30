/**
 * HLTGQ 统一按钮权限 SDK（perm.js）
 * <p>用法：
 * <pre>
 *   &lt;script src="perm.js"&gt;&lt;/script&gt;
 *   &lt;button data-perm="rain:adjust"&gt;修正&lt;/button&gt;              // 声明式：无权限自动隐藏
 *   HltPerm.has('rain:adjust')                                  // 命令式：动态渲染判断
 *   HltPerm.onReady(function (perm) { ... })                    // 权限加载完成回调
 * </pre>
 * <p>权限点编码约定 模块:动作（如 rain:adjust），定义见权限管理页；
 * 未注册权限点的按钮不受控（默认可见）。页面无权访问时展示遮罩（页面级菜单授权）。
 * <p>后端接口：GET /auth/perm/points（权限点集合）、GET /auth/perm/page-access（页面访问权）。
 */
(function () {
  'use strict';

  var HltPerm = {
    /** 权限点集合（编码 → true） */
    points: {},
    /** 当前页面是否可访问（页面级菜单授权） */
    accessible: true,
    /** 权限是否已加载完成 */
    ready: false,
    _callbacks: [],
    _started: false
  };

  /** 判断当前登录人是否拥有权限点 */
  HltPerm.has = function (code) {
    return !!(code && HltPerm.points && HltPerm.points[code] === true);
  };

  /** 权限加载完成回调（已 ready 则立即执行） */
  HltPerm.onReady = function (cb) {
    if (typeof cb !== 'function') {
      return;
    }
    if (HltPerm.ready) {
      try { cb(HltPerm); } catch (e) { /* 回调异常不影响页面 */ }
    } else {
      HltPerm._callbacks.push(cb);
    }
  };

  /** 隐藏无权限按钮：扫描 [data-perm] */
  function hideUnauthorizedButtons() {
    var nodes = document.querySelectorAll('[data-perm]');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var code = el.getAttribute('data-perm');
      if (code && !HltPerm.has(code.trim())) {
        el.style.display = 'none';
        el.setAttribute('data-perm-hidden', '1');
      }
    }
  }

  /** 无权访问遮罩 */
  function showDenyMask() {
    if (document.getElementById('hlt-perm-deny-mask')) {
      return;
    }
    var mask = document.createElement('div');
    mask.id = 'hlt-perm-deny-mask';
    mask.style.cssText = 'position:fixed;inset:0;z-index:99999;background:#f5f7fa;' +
      'display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;';
    var icon = document.createElement('div');
    icon.style.cssText = 'font-size:44px;color:#bfbfbf;line-height:1;';
    icon.textContent = '🔒';
    var text = document.createElement('div');
    text.style.cssText = 'font-size:15px;color:#595959;';
    text.textContent = '无权访问该页面';
    var tip = document.createElement('div');
    tip.style.cssText = 'font-size:13px;color:#8c8c8c;';
    tip.textContent = '如需开通权限，请联系系统管理员在「权限管理」中配置。';
    mask.appendChild(icon);
    mask.appendChild(text);
    mask.appendChild(tip);
    document.body.appendChild(mask);
  }

  function fetchJson(url) {
    return fetch(url, { credentials: 'include', headers: { Accept: 'application/json' } })
      .then(function (res) {
        if (!res.ok) {
          throw new Error('HTTP ' + res.status);
        }
        return res.json();
      });
  }

  /** 接口基址（与手写页面约定一致：Nginx 按 /hltgq-site 前缀路由到本服务） */
  var API_BASE = '/hltgq-site';

  function finish() {
    HltPerm.ready = true;
    var cbs = HltPerm._callbacks;
    HltPerm._callbacks = [];
    for (var i = 0; i < cbs.length; i++) {
      try { cbs[i](HltPerm); } catch (e) { /* 回调异常不影响页面 */ }
    }
  }

  function load() {
    if (HltPerm._started) {
      return;
    }
    HltPerm._started = true;
    // 权限点集合（失败按空集处理：未注册按钮不受控，页面按钮全可见）
    var pointsTask = fetchJson(API_BASE + '/auth/perm/points')
      .then(function (body) {
        var arr = body && body.data;
        var points = {};
        if (arr && arr.length) {
          for (var i = 0; i < arr.length; i++) {
            points[arr[i]] = true;
          }
        }
        HltPerm.points = points;
      })
      .catch(function () { HltPerm.points = {}; });
    // 页面访问权（失败按可访问处理：不阻塞正常使用）
    var accessTask = fetchJson(API_BASE + '/auth/perm/page-access?path=' + encodeURIComponent(location.pathname))
      .then(function (body) {
        HltPerm.accessible = !(body && body.data && body.data.accessible === false);
      })
      .catch(function () { HltPerm.accessible = true; });
    Promise.all([pointsTask, accessTask]).then(function () {
      if (!HltPerm.accessible) {
        showDenyMask();
      } else {
        hideUnauthorizedButtons();
      }
      finish();
    });
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', load);
  } else {
    load();
  }

  window.HltPerm = HltPerm;
})();
