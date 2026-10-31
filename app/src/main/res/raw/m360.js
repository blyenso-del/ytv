(() => {
    const body = document.body;
    body.style.position = 'fixed';
    body.style.top = '0';
    body.style.left = '0';
    body.style.width = '100vw';
    body.style.height = '100vh';
    body.style.backgroundColor = '#000';
    body.style.overflow = 'hidden';

    // 隐藏聊天室、下载APP、开屏提示等干扰元素
    const hideSelectors = [
        '.chat-box', '.chat-container', '.chat-room',
        '.download-bar', '.download-app', '.app-download',
        '.uni-tabbar', '.van-tabs', '.header-bar',
        '.float-box', '.ad-box', '.pop-box'
    ];
    hideSelectors.forEach(sel => {
        try {
            document.querySelectorAll(sel).forEach(el => el.style.display = 'none');
        } catch (_) {}
    });

    const styleVideo = (video) => {
        video.setAttribute('autoplay', 'true');
        video.setAttribute('playsinline', 'true');
        video.setAttribute('webkit-playsinline', 'true');
        video.style.position = 'fixed';
        video.style.top = '0';
        video.style.left = '0';
        video.style.width = '100vw';
        video.style.height = '100vh';
        video.style.objectFit = 'contain';
        video.style.backgroundColor = '#000';
        video.style.zIndex = '99999';
        try {
            video.muted = false;
            video.play().catch(() => {});
        } catch (_) {}
    };

    const tryPlay = () => {
        const container = document.querySelector('.player-container') || document.querySelector('.player-wrapper');
        if (container) {
            container.click();
        }
        // 查找所有可能的播放按钮
        document.querySelectorAll('button, div, i, span').forEach(el => {
            const cls = (el.className || '').toString();
            if (cls.includes('play') || cls.includes('start')) {
                try { el.click(); } catch (_) {}
            }
        });

        const video = document.querySelector('video');
        if (video) {
            styleVideo(video);
            if (!video.paused && video.videoWidth > 0) {
                return true;
            }
        }
        return false;
    };

    // 立即尝试一次
    tryPlay();

    let attempts = 0;
    const interval = setInterval(() => {
        attempts++;
        const isPlaying = tryPlay();
        if (isPlaying || attempts >= 20) {
            clearInterval(interval);
            console.log('success');
        }
    }, 400);
})();
