import Foundation

/// 只读探针：取网页顶栏的底色，报给 native 用来染标题栏，
/// 让红绿灯那一栏与页面连成一片。不改动页面任何样式与布局——远程页不属于本仓库。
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
            // 取顶部中央：左上角常落在左侧项目边栏上，颜色与标题栏相邻的顶部不同
            var el = document.elementFromPoint(Math.floor(window.innerWidth * 0.5), 2)
                  || document.elementFromPoint(0, 0) || document.body;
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
          // 主题可能晚于首屏才生效（React 挂载后切换深浅色），页面重排也会改顶部底色。
          // 只在加载时轮询几秒会漏掉这些变化，标题栏就会冻在旧颜色上，因此持续观察。
          new MutationObserver(report).observe(document.documentElement, {
            attributes: true, attributeFilter: ['class', 'style', 'data-zcode-bootstrap-theme']
          });
          if (window.matchMedia) {
            window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', report);
          }
          window.addEventListener('load', report);
          // 兜底：部分布局变化不触发上面的观察，前 20 秒内定期补报
          var tries = 0;
          var timer = setInterval(function () {
            report();
            if (++tries >= 40) clearInterval(timer);
          }, 500);
        })();
        """
}
