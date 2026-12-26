/**
 * 数据范围前端辅助：读取当前登录人数据范围（/hltgq-site/auth/current-user 的 dataScope）。
 * - 麻塘湖部门（mthsksnglzx）/ 角色（MTH）登录人 dataScope="mth"：
 *   仅展示麻塘湖灌区数据，实时监测页收敛到「麻塘湖灌区」Tab，隐藏花凉亭水库 / 花凉亭灌区 Tab。
 * - 请求结果在页面生命周期内缓存，只请求一次。
 * - 在数据范围返回并应用完 Tab 之前先隐藏页面，避免默认 HTML 中的花凉亭 Tab / 面板闪现。
 */
(function (global) {
  var scopePromise = null;
  var pendingClass = 'hlt-scope-pending';
  var pendingTimer = null;

  function setPending() {
    try {
      if (document.documentElement) {
        document.documentElement.classList.add(pendingClass);
      }
      var style = document.getElementById('hlt-scope-pending-style');
      if (!style) {
        style = document.createElement('style');
        style.id = 'hlt-scope-pending-style';
        style.textContent = 'html.' + pendingClass + ' body{visibility:hidden !important}';
        (document.head || document.documentElement).appendChild(style);
      }
      pendingTimer = setTimeout(clearPending, 15000);
    } catch (e) {
      /* ignore */
    }
  }

  function clearPending() {
    try {
      if (pendingTimer) {
        clearTimeout(pendingTimer);
        pendingTimer = null;
      }
      if (document.documentElement) {
        document.documentElement.classList.remove(pendingClass);
      }
    } catch (e) {
      /* ignore */
    }
  }

  function loadScope() {
    if (!scopePromise) {
      scopePromise = fetch('/hltgq-site/auth/current-user', { credentials: 'include' })
        .then(function (res) {
          return res.ok ? res.json() : null;
        })
        .then(function (user) {
          return (user && user.dataScope) || '';
        })
        .catch(function () {
          return '';
        });
    }
    return scopePromise;
  }

  /** 隐藏除麻塘湖外的主 Tab，并激活麻塘湖 Tab 与面板（DOM 约定：.tab-item[data-tab="mth"]、.panel#panel-mth） */
  function showMthOnlyTabs() {
    document.querySelectorAll('.tab-item[data-tab]').forEach(function (tab) {
      if (tab.dataset.tab !== 'mth') {
        tab.style.display = 'none';
        tab.classList.remove('active');
      }
    });
    document.querySelectorAll('.tab-item[data-tab="mth"]').forEach(function (tab) {
      tab.classList.add('active');
    });
    document.querySelectorAll('.panel').forEach(function (panel) {
      if (panel.id && panel.id !== 'panel-mth') {
        panel.classList.remove('active');
      }
    });
    var mthPanel = document.getElementById('panel-mth');
    if (mthPanel) mthPanel.classList.add('active');
  }

  function isMth() {
    return loadScope().then(function (scope) {
      return new Promise(function (resolve) {
        var apply = function () {
          var mth = scope === 'mth';
          if (mth) showMthOnlyTabs();
          clearPending();
          resolve(mth);
        };
        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', apply, { once: true });
        } else {
          apply();
        }
      });
    });
  }

  setPending();
  // 尽早发起请求，缩短页面等待数据范围的时间
  loadScope();

  global.HltScope = {
    load: loadScope,
    isMth: isMth,
    showMthOnlyTabs: showMthOnlyTabs
  };
})(window);
