package com.dublive.live

/**
 * v1.0.38 — "Chế độ phụ đề": in-page JS that reads the video's
 * SUBTITLE TEXT instead of the audio. Three sources, best first:
 *  1. HTML5 textTracks on the <video> element (generic sites that
 *     use a <track kind="subtitles">) — cues fire via cuechange
 *     plus a 500 ms poll; each new cue is sent to the service.
 *  2. YouTube timedtext — YouTube renders captions in its own
 *     overlay (no textTracks), so the JS reads the signed caption
 *     track baseUrl from window.ytInitialPlayerResponse and fetches
 *     it (+fmt=json3) in-page (same origin, the page's session — a
 *     bare timedtext URL without the signature returns an empty
 *     body), then sends the whole cue list to the service.
 *  3. Bilibili — the player v2 API (pagelist -> v2 -> subtitle_url)
 *     is called in-page (the page's session cookies; a bare
 *     server-side call returns an empty subtitle list for most
 *     videos, see the hub work 05/12). The subtitle JSON body is
 *     sent as a cue list.
 * The service schedules the fetched lists by the video's
 * currentTime (reported every 500 ms) and translates + speaks
 * each cue. The JS only SENDS cues/time to the service while
 * window.__dubLiveSubActive is true (MainActivity sets it when a
 * subtitle-mode session starts); the YouTube/Bilibili list fetch
 * runs once per video even before dubbing starts, so the list is
 * already cached when the user presses start.
 * The JS never touches the audio, the tap, or the delay canvas.
 * Seeking back clears the sent-cue dedup so cues are re-sent.
 */
object SubtitleJs {
    const val INJECT = """
(function() {
  if (window.__dubLiveSubInstalled) return;
  window.__dubLiveSubInstalled = true;
  window.__dubLiveSubActive = false;
  window.__dubLiveSubSent = {};
  window.__dubLiveSubListFor = '';
  window.__dubLiveSubList = null;
  window.__dubLiveSubListSent = false;
  window.__dubLiveSubLastTime = -1;
  window.__dubLiveSubLastPaused = false;
  window.__dubLiveSubPrevT = -1;

  function bestVideo() {
    var best = null, bestScore = 0;
    var vs = document.querySelectorAll('video');
    for (var i = 0; i < vs.length; i++) {
      var v = vs[i];
      try {
        var r = v.getBoundingClientRect();
        if (r.width < 50 || r.height < 50) continue;
        var vis = r.width * r.height;
        var cs = getComputedStyle(v);
        if (cs.display === 'none' || cs.visibility === 'hidden') continue;
        if (vis > bestScore) { bestScore = vis; best = v; }
      } catch (e) {}
    }
    return best;
  }

  function armTracks(v) {
    if (!v || !v.textTracks) return;
    for (var i = 0; i < v.textTracks.length; i++) {
      var t = v.textTracks[i];
      try {
        if (t.mode === 'disabled') t.mode = 'hidden';
        if (!t.__dubLiveArmed) {
          t.__dubLiveArmed = true;
          t.addEventListener('cuechange', function() { scanCues(v); });
        }
      } catch (e) {}
    }
  }

  function scanCues(v) {
    if (!window.__dubLiveSubActive) return;
    if (!v || !v.textTracks) return;
    for (var i = 0; i < v.textTracks.length; i++) {
      var t = v.textTracks[i];
      var cues = t.activeCues;
      if (!cues) continue;
      var label = (t.label || t.language || 'track');
      for (var j = 0; j < cues.length; j++) {
        var c = cues[j];
        var text = (c.text || '').replace(/<[^>]*>/g, '').trim();
        if (!text) continue;
        var key = label + '|' + c.startTime + '|' + text;
        if (window.__dubLiveSubSent[key]) continue;
        window.__dubLiveSubSent[key] = 1;
        try {
          window.DubLiveAudio.onSubtitleCue(text, c.startTime, c.endTime, label);
        } catch (e) {}
      }
    }
  }

  function fetchYouTube() {
    try {
      var pr = window.ytInitialPlayerResponse;
      if (!pr) return;
      var cap = pr.captions && pr.captions.playerCaptionsTracklistRenderer;
      var tracks = cap && cap.captionTracks;
      if (!tracks || !tracks.length) return;
      var pick = null;
      for (var i = 0; i < tracks.length; i++) {
        var lc = (tracks[i].languageCode || '').toLowerCase();
        if (lc.indexOf('zh') === 0) { pick = tracks[i]; break; }
      }
      if (!pick) pick = tracks[0];
      var url = pick.baseUrl;
      if (!url) return;
      if (url.indexOf('fmt=') < 0) url += (url.indexOf('?') >= 0 ? '&' : '?') + 'fmt=json3';
      fetch(url).then(function(r) { return r.json(); }).then(function(j) {
        var evs = (j && j.events) || [];
        var cues = [];
        for (var k = 0; k < evs.length; k++) {
          var e = evs[k];
          if (!e.segs) continue;
          var txt = '';
          for (var s = 0; s < e.segs.length; s++) txt += (e.segs[s].utf8 || '');
          txt = txt.trim();
          if (!txt) continue;
          cues.push({ text: txt, start: (e.tStartMs || 0) / 1000, end: ((e.tStartMs || 0) + (e.dDurationMs || 0)) / 1000 });
        }
        if (cues.length) {
          window.__dubLiveSubList = cues;
          window.__dubLiveSubListSent = false;
          sendList('YouTube');
        }
      }).catch(function() {});
    } catch (e) {}
  }

  function fetchBilibili(bvid) {
    try {
      fetch('https://api.bilibili.com/x/player/pagelist?bvid=' + bvid)
        .then(function(r) { return r.json(); })
        .then(function(pl) {
          var cid = pl && pl.data && pl.data[0] && pl.data[0].cid;
          if (!cid) return null;
          return fetch('https://api.bilibili.com/x/player/v2?bvid=' + bvid + '&cid=' + cid);
        })
        .then(function(r) { return r ? r.json() : null; })
        .then(function(v2) {
          var subs = v2 && v2.data && v2.data.subtitle && v2.data.subtitle.subtitles;
          if (!subs || !subs.length) return null;
          var pick = null;
          for (var i = 0; i < subs.length; i++) {
            var lan = (subs[i].lan || '').toLowerCase();
            if (lan.indexOf('zh') === 0 || lan.indexOf('ai-zh') === 0) { pick = subs[i]; break; }
          }
          if (!pick) pick = subs[0];
          if (!pick.subtitle_url) return null;
          return fetch(pick.subtitle_url);
        })
        .then(function(r) { return r ? r.json() : null; })
        .then(function(sub) {
          var body = (sub && sub.body) || [];
          var cues = [];
          for (var k = 0; k < body.length; k++) {
            var c = body[k];
            var txt = (c.content || '').trim();
            if (!txt) continue;
            cues.push({ text: txt, start: c.from || 0, end: c.to || (c.from || 0) + 1 });
          }
          if (cues.length) {
            window.__dubLiveSubList = cues;
            window.__dubLiveSubListSent = false;
            sendList('Bilibili');
          }
        }).catch(function() {});
    } catch (e) {}
  }

  function sendList(source) {
    if (!window.__dubLiveSubActive) return;
    var cues = window.__dubLiveSubList;
    if (!cues || !cues.length) return;
    try {
      window.DubLiveAudio.onSubtitleList(source, JSON.stringify(cues));
      window.__dubLiveSubListSent = true;
    } catch (e) {}
  }

  function detectSource() {
    var host = location.hostname || '';
    var href = location.href || '';
    var key = '';
    if (host.indexOf('youtube.com') >= 0 || host.indexOf('youtu.be') >= 0) {
      var m = href.match(/[?&]v=([A-Za-z0-9_-]{6,})/);
      key = 'yt:' + (m ? m[1] : href);
      if (window.__dubLiveSubListFor !== key) {
        window.__dubLiveSubListFor = key;
        window.__dubLiveSubList = null;
        window.__dubLiveSubListSent = false;
        fetchYouTube();
      }
      return 'YouTube';
    }
    if (host.indexOf('bilibili.com') >= 0) {
      var bm = href.match(/BV[0-9A-Za-z]{10}/);
      key = 'bili:' + (bm ? bm[0] : href);
      if (window.__dubLiveSubListFor !== key) {
        window.__dubLiveSubListFor = key;
        window.__dubLiveSubList = null;
        window.__dubLiveSubListSent = false;
        if (bm) fetchBilibili(bm[0]);
      }
      return 'Bilibili';
    }
    return '';
  }

  function tick() {
    try {
      var v = bestVideo();
      var src = detectSource();
      if (v) {
        armTracks(v);
        scanCues(v);
        var t = v.currentTime || 0;
        var paused = !!v.paused;
        var hasTrack = false;
        try { hasTrack = !!(v.textTracks && v.textTracks.length); } catch (e) {}
        if (window.__dubLiveSubPrevT >= 0 && t < window.__dubLiveSubPrevT - 2) {
          window.__dubLiveSubSent = {};
          window.__dubLiveSubListSent = false;
        }
        window.__dubLiveSubPrevT = t;
        if (window.__dubLiveSubActive && (Math.abs(t - window.__dubLiveSubLastTime) > 0.4 || paused !== window.__dubLiveSubLastPaused)) {
          window.__dubLiveSubLastTime = t;
          window.__dubLiveSubLastPaused = paused;
          try {
            window.DubLiveAudio.onSubtitleTime(t, paused, location.href || '', hasTrack, src);
          } catch (e) {}
        }
        if (window.__dubLiveSubActive && window.__dubLiveSubList && window.__dubLiveSubList.length && !window.__dubLiveSubListSent) {
          sendList(src || 'track');
        }
      }
    } catch (e) {}
    setTimeout(tick, 500);
  }
  setTimeout(tick, 500);
})();
"""
}
