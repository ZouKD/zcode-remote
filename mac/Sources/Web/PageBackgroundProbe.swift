import Foundation

/// 只读探针：取网页顶栏的底色，报给 native 用来染标题栏，
/// 让红绿灯那一栏与网页连成一片。不改动页面任何样式与布局——远程页不属于本仓库。
enum PageBackgroundProbe {
    static let handlerName = "zcodePageBackground"

    static let source = """
        (function () {
          function backgroundOf(el) {
            while (el) {
              var c = getComputedStyle(el).backgroundColor;
              if (c && c !== 'rgba(0, 0, 0, 0)' && c !== 'transparent') return c;
              el = el.parentElement;
            }
            return null;
          }
          function report() {
            var el = document.elementFromPoint(0, 0) || document.body;
            if (!el) return;
            var bg = backgroundOf(el);
            if (!bg) return;
            var m = bg.match(/rgba?\\(([^)]+)\\)/);
            if (!m) return;
            var p = m[1].split(',');
            var bridge = window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers['\(handlerName)'];
            if (!bridge) return;
            bridge.postMessage({
              r: parseFloat(p[0]), g: parseFloat(p[1]), b: parseFloat(p[2]),
              a: p.length > 3 ? parseFloat(p[3]) : 1
            });
          }
          report();
          // 页面重排后顶栏底色会变（加载完成前后不同），跟着补报几次
          var tries = 0;
          var timer = setInterval(function () {
            report();
            if (++tries >= 8) clearInterval(timer);
          }, 400);
          window.addEventListener('load', report);
        })();
        """
}
