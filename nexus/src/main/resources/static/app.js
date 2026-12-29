(function () {
  'use strict';

  const AVATAR_COLORS = [
    '#007AFF', '#AF52DE', '#34C759', '#FF9500',
    '#FF2D55', '#5856D6', '#00C7BE'
  ];

  const MAX_DEFAULT_UPLOAD = 5 * 1024 * 1024;
  const LOBBY_ID = 'lobby';

  // Persistent device identity (no password required)
  let currentUserId = localStorage.getItem('nexus_user_id');
  let currentUserName = localStorage.getItem('nexus_user_name');
  let currentUserColor = localStorage.getItem('nexus_user_color');
  const needsOnboarding = !currentUserName;

  if (!currentUserId || !/^[a-zA-Z0-9_-]{4,64}$/.test(currentUserId)) {
    currentUserId = 'pc-' + Math.random().toString(16).slice(2, 10) + Date.now().toString(16).slice(-4);
    localStorage.setItem('nexus_user_id', currentUserId);
  }
  if (!currentUserColor) {
    currentUserColor = AVATAR_COLORS[Math.floor(Math.random() * AVATAR_COLORS.length)];
    localStorage.setItem('nexus_user_color', currentUserColor);
  }

  let modalSelectedColor = currentUserColor;
  let maxUploadBytes = MAX_DEFAULT_UPLOAD;
  let activeRoomId = LOBBY_ID;
  let serverMode = 'server';

  let peersById = new Map(); // userId -> { id, name, color, online, lastSeen }
  let messagesByRoom = new Map(); // roomId -> Map<msgId, msg>
  let unreadCounts = new Map(); // roomId -> number
  let typingByRoom = new Map(); // roomId -> Map<userId, { name, expiresAt }>

  let pendingFile = null;
  let pendingPreviewUrl = null;
  let isUploading = false;
  let lastTypingSentAt = 0;
  let typingStopTimer = null;

  let ws = null;
  let reconnectTimer = null;
  let pingTimer = null;
  let reconnectDelay = 1000;
  let telemetrySent = 0;
  let telemetryRecv = 0;
  let lastLatency = null;
  let lastRenderedDateKey = null;

  // DOM references
  const sidebar = document.getElementById('sidebar');
  const sidebarBackdrop = document.getElementById('sidebar-backdrop');
  const btnSidebarOpen = document.getElementById('btn-sidebar-open');
  const btnSidebarClose = document.getElementById('btn-sidebar-close');
  const sidebarOnlineSummary = document.getElementById('sidebar-online-summary');
  const roomLobbyBtn = document.getElementById('room-lobby-btn');
  const unreadLobby = document.getElementById('unread-lobby');
  const onlineList = document.getElementById('online-list');
  const onlineCountEl = document.getElementById('online-count');
  const onlineEmpty = document.getElementById('online-empty');
  const offlineList = document.getElementById('offline-list');
  const offlineCountEl = document.getElementById('offline-count');
  const offlineEmpty = document.getElementById('offline-empty');
  const sidebarSelfAvatar = document.getElementById('sidebar-self-avatar');
  const sidebarSelfName = document.getElementById('sidebar-self-name');
  const btnProfile = document.getElementById('btn-profile');
  const btnProfileHeader = document.getElementById('btn-profile-header');
  const headerUserAvatar = document.getElementById('header-user-avatar');
  const mobileUnreadDot = document.getElementById('mobile-unread-dot');

  const headerRoomAvatar = document.getElementById('header-room-avatar');
  const headerRoomTitle = document.getElementById('header-room-title');
  const peerCountBadge = document.getElementById('peer-count-badge');
  const statusDot = document.getElementById('status-dot');
  const statusLabel = document.getElementById('status-label');
  const detailsToggleBtn = document.getElementById('details-toggle-btn');

  const protocolBanner = document.getElementById('protocol-banner');
  const bannerMode = document.getElementById('banner-mode');
  const bannerGateway = document.getElementById('banner-gateway');
  const bannerUdpPort = document.getElementById('banner-udp-port');
  const bannerMaxUpload = document.getElementById('banner-max-upload');
  const telemetrySummary = document.getElementById('telemetry-summary');
  const telemetryTbody = document.getElementById('telemetry-tbody');
  const btnDemoLoss = document.getElementById('btn-demo-loss');
  const btnDemoFail = document.getElementById('btn-demo-fail');
  const btnDemoStats = document.getElementById('btn-demo-stats');
  const btnDemoClear = document.getElementById('btn-demo-clear');

  const chatPane = document.getElementById('chat-pane');
  const dropOverlay = document.getElementById('drop-overlay');
  const conversationContainer = document.getElementById('conversation-container');
  const emptyState = document.getElementById('empty-state');
  const emptyTitle = document.getElementById('empty-title');
  const emptyDescription = document.getElementById('empty-description');
  const messagesList = document.getElementById('messages-list');
  const typingBar = document.getElementById('typing-bar');
  const typingText = document.getElementById('typing-text');

  const commandPalette = document.getElementById('command-palette');
  const commandPaletteList = document.getElementById('command-palette-list');

  const attachmentPreviewBar = document.getElementById('attachment-preview-bar');
  const attachmentThumb = document.getElementById('attachment-thumb');
  const attachmentFileBadge = document.getElementById('attachment-file-badge');
  const attachmentName = document.getElementById('attachment-name');
  const attachmentSize = document.getElementById('attachment-size');
  const ttlPicker = document.getElementById('ttl-picker');
  const attachmentTtlSelect = document.getElementById('attachment-ttl-select');
  const btnRemoveAttachment = document.getElementById('btn-remove-attachment');
  const uploadProgress = document.getElementById('upload-progress');
  const uploadProgressFill = document.getElementById('upload-progress-fill');

  const composerForm = document.getElementById('composer-form');
  const btnAttachFile = document.getElementById('btn-attach-file');
  const fileInput = document.getElementById('file-input');
  const messageInput = document.getElementById('message-input');
  const sendBtn = document.getElementById('send-btn');

  const profileModal = document.getElementById('profile-modal');
  const profileModalTitle = document.getElementById('profile-modal-title');
  const profileModalDesc = document.getElementById('profile-modal-desc');
  const modalCloseBtn = document.getElementById('modal-close-btn');
  const modalAvatarPreview = document.getElementById('modal-avatar-preview');
  const modalNamePreview = document.getElementById('modal-name-preview');
  const profileNameInput = document.getElementById('profile-name-input');
  const colorPalette = document.getElementById('color-palette');
  const btnSaveProfile = document.getElementById('btn-save-profile');

  const lightboxDialog = document.getElementById('lightbox-dialog');
  const lightboxCloseBtn = document.getElementById('lightbox-close-btn');
  const lightboxImg = document.getElementById('lightbox-img');
  const lightboxCaption = document.getElementById('lightbox-caption');
  const lightboxDownload = document.getElementById('lightbox-download');

  const toastContainer = document.getElementById('toast-container');

  const COMMANDS = [
    { cmd: '/name ', name: '/name <handle>', desc: 'Update your display name' },
    { cmd: '/drop ', name: '/drop <text>', desc: 'Drop 1 internal NXUS UDP packet (retransmit demo)' },
    { cmd: '/fail ', name: '/fail <text>', desc: 'Simulate UDP drop until retry exhaustion' },
    { cmd: '/stats', name: '/stats', desc: 'Show online users & UDP metrics' },
    { cmd: '/clear', name: '/clear', desc: 'Clear messages in this room' },
    { cmd: '/help', name: '/help', desc: 'Show available slash commands' }
  ];

  function getInitials(name) {
    if (!name || !name.trim()) return '?';
    const parts = name.trim().split(/\s+/);
    if (parts.length >= 2) return (parts[0][0] + parts[1][0]).toUpperCase();
    return parts[0].slice(0, 2).toUpperCase();
  }

  function dmRoomId(a, b) {
    return a <= b ? 'dm:' + a + ':' + b : 'dm:' + b + ':' + a;
  }

  function formatBytes(bytes) {
    if (!bytes || bytes < 1024) return (bytes || 0) + ' B';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
    return (bytes / (1024 * 1024)).toFixed(2) + ' MB';
  }

  function formatLastSeen(ts) {
    if (!ts) return 'Offline';
    const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
    if (diffSec < 60) return 'Last seen just now';
    if (diffSec < 3600) return 'Last seen ' + Math.floor(diffSec / 60) + 'm ago';
    if (diffSec < 86400) return 'Last seen ' + Math.floor(diffSec / 3600) + 'h ago';
    const d = new Date(ts);
    return 'Last seen ' + d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
  }

  function showToast(text, kind) {
    if (!toastContainer) return;
    const t = document.createElement('div');
    t.className = 'toast' + (kind ? ' ' + kind : '');
    t.textContent = text;
    toastContainer.appendChild(t);
    setTimeout(function () {
      t.remove();
    }, 3400);
  }

  function init() {
    updateSelfAvatars();
    setupEventListeners();
    setInterval(refreshRelativeTimesAndTyping, 15000);
    setInterval(cleanupTypingUI, 1000);

    if (needsOnboarding) {
      openProfileModal(true);
    } else {
      connectWebSocket();
    }
    loadStatusFallback();
  }

  function updateSelfAvatars() {
    const displayName = currentUserName || 'Guest';
    const initials = getInitials(displayName);
    if (headerUserAvatar) {
      headerUserAvatar.textContent = initials;
      headerUserAvatar.style.backgroundColor = currentUserColor;
    }
    if (sidebarSelfAvatar) {
      sidebarSelfAvatar.textContent = initials;
      sidebarSelfAvatar.style.backgroundColor = currentUserColor;
    }
    if (sidebarSelfName) {
      sidebarSelfName.textContent = displayName;
    }
  }

  function setupEventListeners() {
    if (btnSidebarOpen) btnSidebarOpen.addEventListener('click', openSidebar);
    if (btnSidebarClose) btnSidebarClose.addEventListener('click', closeSidebar);
    if (sidebarBackdrop) sidebarBackdrop.addEventListener('click', closeSidebar);

    if (roomLobbyBtn) {
      roomLobbyBtn.addEventListener('click', function () {
        switchRoom(LOBBY_ID);
      });
    }

    if (detailsToggleBtn) {
      detailsToggleBtn.addEventListener('click', function () {
        protocolBanner.classList.toggle('hidden');
      });
    }

    if (btnProfile) btnProfile.addEventListener('click', function () { openProfileModal(false); });
    if (btnProfileHeader) btnProfileHeader.addEventListener('click', function () { openProfileModal(false); });
    if (modalCloseBtn) modalCloseBtn.addEventListener('click', closeProfileModal);
    if (profileModal) {
      profileModal.addEventListener('click', function (e) {
        if (e.target === profileModal && !needsOnboardingOrEmpty()) {
          closeProfileModal();
        }
      });
      profileModal.addEventListener('cancel', function (e) {
        if (needsOnboardingOrEmpty()) e.preventDefault();
      });
    }
    if (profileNameInput) {
      profileNameInput.addEventListener('input', updateModalPreview);
      profileNameInput.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') {
          e.preventDefault();
          saveProfile();
        }
      });
    }
    if (btnSaveProfile) btnSaveProfile.addEventListener('click', saveProfile);

    if (lightboxCloseBtn) lightboxCloseBtn.addEventListener('click', function () { lightboxDialog.close(); });
    if (lightboxDialog) {
      lightboxDialog.addEventListener('click', function (e) {
        if (e.target === lightboxDialog) lightboxDialog.close();
      });
    }

    if (btnDemoLoss) btnDemoLoss.addEventListener('click', function () { submitCommandDirect('/drop Testing automatic NXUS UDP retransmission'); });
    if (btnDemoFail) btnDemoFail.addEventListener('click', function () { submitCommandDirect('/fail Testing peer retry exhaustion'); });
    if (btnDemoStats) btnDemoStats.addEventListener('click', function () { submitCommandDirect('/stats'); });
    if (btnDemoClear) btnDemoClear.addEventListener('click', function () { submitCommandDirect('/clear'); });

    if (btnAttachFile && fileInput) {
      btnAttachFile.addEventListener('click', function () { fileInput.click(); });
      fileInput.addEventListener('change', function () {
        if (fileInput.files && fileInput.files[0]) {
          stageFile(fileInput.files[0]);
          fileInput.value = '';
        }
      });
    }
    if (btnRemoveAttachment) btnRemoveAttachment.addEventListener('click', clearPendingAttachment);

    // Drag-and-drop files onto chat pane
    let dragDepth = 0;
    chatPane.addEventListener('dragenter', function (e) {
      if (e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files')) {
        e.preventDefault();
        dragDepth++;
        dropOverlay.classList.remove('hidden');
      }
    });
    chatPane.addEventListener('dragover', function (e) {
      if (dragDepth > 0) e.preventDefault();
    });
    chatPane.addEventListener('dragleave', function () {
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) dropOverlay.classList.add('hidden');
    });
    chatPane.addEventListener('drop', function (e) {
      e.preventDefault();
      dragDepth = 0;
      dropOverlay.classList.add('hidden');
      if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0]) {
        stageFile(e.dataTransfer.files[0]);
      }
    });

    // Paste images from clipboard
    messageInput.addEventListener('paste', function (e) {
      const items = e.clipboardData && e.clipboardData.items;
      if (!items) return;
      for (let i = 0; i < items.length; i++) {
        if (items[i].kind === 'file') {
          const file = items[i].getAsFile();
          if (file) {
            e.preventDefault();
            stageFile(file);
            return;
          }
        }
      }
    });

    messageInput.addEventListener('input', function () {
      autoResizeTextarea();
      updateSendButtonState();
      handleCommandAutocomplete();
      emitTypingSignal();
    });

    messageInput.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        if (!commandPalette.classList.contains('hidden') && commandPaletteList.firstChild) {
          const selected = commandPaletteList.querySelector('.selected') || commandPaletteList.firstChild;
          if (selected && selected.dataset.cmd) {
            selectCommand(selected.dataset.cmd);
            return;
          }
        }
        if (!sendBtn.disabled) {
          sendMessage();
        }
      } else if (e.key === 'Escape') {
        hideCommandPalette();
      }
    });

    document.addEventListener('click', function (e) {
      if (!commandPalette.contains(e.target) && e.target !== messageInput) {
        hideCommandPalette();
      }
    });

    composerForm.addEventListener('submit', function (e) {
      e.preventDefault();
      hideCommandPalette();
      sendMessage();
    });

    // Refresh presence when tab regains focus
    document.addEventListener('visibilitychange', function () {
      if (document.visibilityState === 'visible' && ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ action: 'PING' }));
      }
    });
  }

  function needsOnboardingOrEmpty() {
    return !currentUserName;
  }

  function openSidebar() {
    sidebar.classList.add('open');
    sidebarBackdrop.classList.remove('hidden');
  }

  function closeSidebar() {
    sidebar.classList.remove('open');
    sidebarBackdrop.classList.add('hidden');
  }

  function openProfileModal(isFirstJoin) {
    modalSelectedColor = currentUserColor;
    profileModalTitle.textContent = isFirstJoin ? 'Join NEXUS Chat' : 'Your NEXUS Identity';
    profileModalDesc.textContent = isFirstJoin
      ? 'Pick a display name and avatar color so others can see you online and send direct messages.'
      : 'Update how your name and avatar appear to everyone across the server.';
    btnSaveProfile.textContent = isFirstJoin ? 'Join Chat' : 'Save Changes';
    modalCloseBtn.style.visibility = isFirstJoin ? 'hidden' : 'visible';
    profileNameInput.value = currentUserName || '';
    updateModalPreview();
    renderColorSwatches();
    if (!profileModal.open) {
      profileModal.showModal();
    }
    setTimeout(function () { profileNameInput.focus(); }, 50);
  }

  function closeProfileModal() {
    if (profileModal.open) profileModal.close();
  }

  function updateModalPreview() {
    const name = profileNameInput.value.trim() || 'Guest';
    modalAvatarPreview.textContent = getInitials(name);
    modalAvatarPreview.style.backgroundColor = modalSelectedColor;
    modalNamePreview.textContent = name;
  }

  function renderColorSwatches() {
    colorPalette.innerHTML = '';
    AVATAR_COLORS.forEach(function (color) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'color-swatch' + (color === modalSelectedColor ? ' active' : '');
      btn.style.backgroundColor = color;
      btn.setAttribute('aria-label', 'Select color ' + color);
      btn.addEventListener('click', function () {
        modalSelectedColor = color;
        renderColorSwatches();
        updateModalPreview();
      });
      colorPalette.appendChild(btn);
    });
  }

  function saveProfile() {
    const name = profileNameInput.value.trim();
    if (!name) {
      showToast('Please enter a display name', 'error');
      profileNameInput.focus();
      return;
    }
    const wasFirstJoin = !currentUserName;
    currentUserName = name.slice(0, 24);
    currentUserColor = modalSelectedColor;
    localStorage.setItem('nexus_user_name', currentUserName);
    localStorage.setItem('nexus_user_color', currentUserColor);
    updateSelfAvatars();
    closeProfileModal();

    if (wasFirstJoin && (!ws || ws.readyState !== WebSocket.OPEN)) {
      connectWebSocket();
    } else {
      sendProfileUpdate('SET_PROFILE');
    }
  }

  function sendProfileUpdate(action) {
    if (ws && ws.readyState === WebSocket.OPEN && currentUserName) {
      ws.send(JSON.stringify({
        action: action || 'SET_PROFILE',
        senderId: currentUserId,
        name: currentUserName,
        color: currentUserColor
      }));
    }
  }

  function stageFile(file) {
    if (file.size > maxUploadBytes) {
      showToast('File too large. Maximum allowed size is ' + formatBytes(maxUploadBytes) + '.', 'error');
      return;
    }
    if (file.size === 0) {
      showToast('Cannot attach an empty file.', 'error');
      return;
    }

    clearPendingAttachment();
    pendingFile = file;

    const isImg = /^image\/(png|jpeg|jpg|webp|gif)$/i.test(file.type);
    attachmentName.textContent = file.name || 'image.png';
    attachmentSize.textContent = formatBytes(file.size);

    if (isImg) {
      pendingPreviewUrl = URL.createObjectURL(file);
      attachmentThumb.src = pendingPreviewUrl;
      attachmentThumb.classList.remove('hidden');
      attachmentFileBadge.classList.add('hidden');
      ttlPicker.classList.remove('hidden');
    } else {
      attachmentThumb.classList.add('hidden');
      attachmentFileBadge.classList.remove('hidden');
      const ext = (file.name && file.name.includes('.')) ? file.name.split('.').pop().slice(0, 4).toUpperCase() : 'FILE';
      attachmentFileBadge.textContent = ext;
      ttlPicker.classList.add('hidden');
      attachmentTtlSelect.value = '0';
    }

    attachmentPreviewBar.classList.remove('hidden');
    updateSendButtonState();
    messageInput.focus();
  }

  function clearPendingAttachment() {
    pendingFile = null;
    if (pendingPreviewUrl) {
      URL.revokeObjectURL(pendingPreviewUrl);
      pendingPreviewUrl = null;
    }
    attachmentThumb.src = '';
    attachmentPreviewBar.classList.add('hidden');
    uploadProgress.classList.add('hidden');
    uploadProgressFill.style.width = '0%';
    attachmentTtlSelect.value = '0';
    updateSendButtonState();
  }

  function uploadPendingFile(file, ttlSeconds) {
    return new Promise(function (resolve, reject) {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/upload', true);
      xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name || 'upload.bin'));
      xhr.setRequestHeader('X-File-Mime', file.type || 'application/octet-stream');
      xhr.setRequestHeader('X-TTL-Seconds', String(ttlSeconds || 0));
      xhr.setRequestHeader('X-Room-Id', activeRoomId);

      uploadProgress.classList.remove('hidden');
      xhr.upload.onprogress = function (e) {
        if (e.lengthComputable) {
          uploadProgressFill.style.width = Math.round((e.loaded / e.total) * 100) + '%';
        }
      };

      xhr.onload = function () {
        if (xhr.status >= 200 && xhr.status < 300) {
          try {
            resolve(JSON.parse(xhr.responseText));
          } catch (err) {
            reject(new Error('Invalid upload response'));
          }
        } else {
          let errMsg = 'Upload failed (' + xhr.status + ')';
          try {
            const parsed = JSON.parse(xhr.responseText);
            if (parsed.error) errMsg = parsed.error;
          } catch (ignored) {}
          reject(new Error(errMsg));
        }
      };

      xhr.onerror = function () {
        reject(new Error('Network error while uploading file'));
      };

      xhr.send(file);
    });
  }

  function switchRoom(roomId) {
    activeRoomId = roomId;
    unreadCounts.delete(roomId);
    updateUnreadBadges();
    updateSidebarActiveState();
    updateActiveRoomHeader();
    closeSidebar();

    if (roomId === LOBBY_ID) {
      messageInput.placeholder = 'Message Global Lobby…';
      renderRoomMessages(roomId);
      sendMarkRead(roomId);
    } else {
      const peerId = getOtherUserIdFromDm(roomId);
      const peer = peersById.get(peerId);
      messageInput.placeholder = 'Message ' + (peer ? peer.name : 'user') + '…';
      fetchRoomHistory(roomId);
    }
    updateTypingUI();
    messageInput.focus();
  }

  function getOtherUserIdFromDm(roomId) {
    if (!roomId || !roomId.startsWith('dm:')) return null;
    const parts = roomId.slice(3).split(':');
    if (parts.length !== 2) return null;
    return parts[0] === currentUserId ? parts[1] : parts[0];
  }

  function fetchRoomHistory(roomId) {
    const url = '/api/messages?roomId=' + encodeURIComponent(roomId) + '&userId=' + encodeURIComponent(currentUserId) + '&limit=150';
    fetch(url)
      .then(function (res) {
        if (!res.ok) throw new Error('Failed to load messages');
        return res.json();
      })
      .then(function (data) {
        const roomMap = new Map();
        if (Array.isArray(data.messages)) {
          data.messages.forEach(function (m) { roomMap.set(m.id, m); });
        }
        messagesByRoom.set(roomId, roomMap);
        if (activeRoomId === roomId) {
          renderRoomMessages(roomId);
          sendMarkRead(roomId);
        }
      })
      .catch(function () {
        showToast('Could not load conversation history', 'error');
      });
  }

  function sendMarkRead(roomId) {
    if (ws && ws.readyState === WebSocket.OPEN && currentUserName) {
      ws.send(JSON.stringify({
        action: 'MARK_READ',
        roomId: roomId,
        timestamp: Date.now()
      }));
    }
  }

  function updateSidebarActiveState() {
    if (roomLobbyBtn) {
      roomLobbyBtn.classList.toggle('active', activeRoomId === LOBBY_ID);
    }
    document.querySelectorAll('.person-room-btn').forEach(function (el) {
      el.classList.toggle('active', el.dataset.room === activeRoomId);
    });
  }

  function updateActiveRoomHeader() {
    if (activeRoomId === LOBBY_ID) {
      headerRoomTitle.textContent = 'Global Lobby';
      headerRoomAvatar.style.background = 'linear-gradient(135deg, #007AFF, #34C759)';
      headerRoomAvatar.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"></path></svg>';
      let onlineCount = 0;
      peersById.forEach(function (p) { if (p.online) onlineCount++; });
      const label = Math.max(1, onlineCount) + ' online';
      peerCountBadge.textContent = label;
      peerCountBadge.classList.remove('offline');
      emptyTitle.textContent = 'Global Lobby';
      emptyDescription.textContent = 'Messages sent here are visible to everyone on this server.';
    } else {
      const peerId = getOtherUserIdFromDm(activeRoomId);
      const peer = peersById.get(peerId);
      const name = peer ? peer.name : 'Direct Message';
      headerRoomTitle.textContent = name;
      headerRoomAvatar.style.background = (peer && peer.color) || '#8E8E93';
      headerRoomAvatar.textContent = getInitials(name);
      if (peer && peer.online) {
        peerCountBadge.textContent = 'Online';
        peerCountBadge.classList.remove('offline');
      } else {
        peerCountBadge.textContent = peer ? formatLastSeen(peer.lastSeen) : 'Offline';
        peerCountBadge.classList.add('offline');
      }
      emptyTitle.textContent = 'Direct message with ' + name;
      emptyDescription.textContent = peer && peer.online
        ? 'Only you and ' + name + ' can see this conversation.'
        : name + ' is offline right now — they will see your message when they return.';
    }
  }

  function updatePeerRoster(peers) {
    peersById.clear();
    if (Array.isArray(peers)) {
      peers.forEach(function (p) {
        if (p && p.id) peersById.set(p.id, p);
      });
    }

    const othersOnline = [];
    const othersOffline = [];
    let totalOnline = 0;

    peersById.forEach(function (p) {
      if (p.online) totalOnline++;
      if (p.id === currentUserId) return;
      if (p.online) othersOnline.push(p);
      else othersOffline.push(p);
    });

    onlineList.innerHTML = '';
    offlineList.innerHTML = '';

    othersOnline.forEach(function (p) { onlineList.appendChild(createPersonItem(p, true)); });
    othersOffline.forEach(function (p) { offlineList.appendChild(createPersonItem(p, false)); });

    onlineCountEl.textContent = String(othersOnline.length);
    offlineCountEl.textContent = String(othersOffline.length);
    onlineEmpty.classList.toggle('hidden', othersOnline.length > 0);
    offlineEmpty.classList.toggle('hidden', othersOffline.length > 0);

    sidebarOnlineSummary.textContent = totalOnline + ' online · ' + peersById.size + ' known';
    updateActiveRoomHeader();
    updateUnreadBadges();
  }

  function createPersonItem(peer, isOnline) {
    const roomId = dmRoomId(currentUserId, peer.id);
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'room-item person-room-btn' + (activeRoomId === roomId ? ' active' : '');
    btn.dataset.room = roomId;

    const avatarWrap = document.createElement('div');
    avatarWrap.className = 'avatar-wrap';

    const avatar = document.createElement('div');
    avatar.className = 'user-avatar';
    avatar.style.backgroundColor = peer.color || '#8E8E93';
    avatar.textContent = getInitials(peer.name);
    avatarWrap.appendChild(avatar);

    const dot = document.createElement('span');
    dot.className = 'presence-dot ' + (isOnline ? 'online' : 'offline');
    avatarWrap.appendChild(dot);

    const body = document.createElement('div');
    body.className = 'room-item-body';

    const nameEl = document.createElement('div');
    nameEl.className = 'room-item-name';
    nameEl.textContent = peer.name || 'Guest';
    body.appendChild(nameEl);

    const metaEl = document.createElement('div');
    metaEl.className = 'room-item-meta' + (isOnline ? ' is-online' : '');
    metaEl.textContent = isOnline ? 'Online' : formatLastSeen(peer.lastSeen);
    body.appendChild(metaEl);

    const badge = document.createElement('span');
    badge.className = 'unread-badge hidden';
    badge.dataset.unreadRoom = roomId;

    btn.appendChild(avatarWrap);
    btn.appendChild(body);
    btn.appendChild(badge);

    btn.addEventListener('click', function () {
      switchRoom(roomId);
    });

    return btn;
  }

  function updateUnreadBadges() {
    let anyUnread = false;

    const lobbyCount = unreadCounts.get(LOBBY_ID) || 0;
    if (unreadLobby) {
      unreadLobby.textContent = String(lobbyCount);
      unreadLobby.classList.toggle('hidden', lobbyCount === 0);
      if (lobbyCount > 0) anyUnread = true;
    }

    document.querySelectorAll('[data-unread-room]').forEach(function (el) {
      const rId = el.dataset.unreadRoom;
      const count = unreadCounts.get(rId) || 0;
      el.textContent = String(count);
      el.classList.toggle('hidden', count === 0);
      if (count > 0) anyUnread = true;
    });

    if (mobileUnreadDot) {
      mobileUnreadDot.classList.toggle('hidden', !anyUnread);
    }
  }

  function refreshRelativeTimesAndTyping() {
    if (peersById.size > 0) {
      updatePeerRoster(Array.from(peersById.values()));
    }
  }

  function emitTypingSignal() {
    if (!ws || ws.readyState !== WebSocket.OPEN || !currentUserName) return;
    const text = messageInput.value.trim();
    if (text.startsWith('/')) return;
    const now = Date.now();
    if (text.length > 0 && now - lastTypingSentAt > 2000) {
      lastTypingSentAt = now;
      ws.send(JSON.stringify({ action: 'TYPING', roomId: activeRoomId, isTyping: true }));
    }
    clearTimeout(typingStopTimer);
    typingStopTimer = setTimeout(function () {
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ action: 'TYPING', roomId: activeRoomId, isTyping: false }));
      }
    }, 2500);
  }

  function handleTypingEvent(data) {
    if (!data || !data.roomId || !data.userId || data.userId === currentUserId) return;
    let map = typingByRoom.get(data.roomId);
    if (!map) {
      map = new Map();
      typingByRoom.set(data.roomId, map);
    }
    if (data.isTyping) {
      map.set(data.userId, { name: data.name || 'Someone', expiresAt: Date.now() + 4000 });
    } else {
      map.delete(data.userId);
    }
    if (data.roomId === activeRoomId) {
      updateTypingUI();
    }
  }

  function cleanupTypingUI() {
    const now = Date.now();
    let changed = false;
    typingByRoom.forEach(function (map) {
      map.forEach(function (info, uid) {
        if (info.expiresAt <= now) {
          map.delete(uid);
          changed = true;
        }
      });
    });
    if (changed) updateTypingUI();
  }

  function updateTypingUI() {
    const map = typingByRoom.get(activeRoomId);
    if (!map || map.size === 0) {
      typingBar.classList.add('hidden');
      return;
    }
    const names = Array.from(map.values()).map(function (v) { return v.name; });
    if (names.length === 1) {
      typingText.textContent = names[0] + ' is typing…';
    } else if (names.length === 2) {
      typingText.textContent = names[0] + ' and ' + names[1] + ' are typing…';
    } else {
      typingText.textContent = 'Several people are typing…';
    }
    typingBar.classList.remove('hidden');
  }

  function connectWebSocket() {
    if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
      return;
    }

    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = protocol + '//' + window.location.host + '/ws';

    try {
      ws = new WebSocket(wsUrl);
    } catch (e) {
      scheduleReconnect();
      return;
    }

    ws.onopen = function () {
      reconnectDelay = 1000;
      updateConnectionStatus('connected', 'Online • Live WebSocket');
      updateSendButtonState();
      sendProfileUpdate('REGISTER');

      clearInterval(pingTimer);
      pingTimer = setInterval(function () {
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ action: 'PING' }));
        }
      }, 25000);
    };

    ws.onmessage = function (event) {
      try {
        const data = JSON.parse(event.data);
        handleSocketMessage(data);
      } catch (err) {
        console.error('Invalid WebSocket JSON:', err);
      }
    };

    ws.onclose = function () {
      clearInterval(pingTimer);
      updateConnectionStatus('disconnected', 'Offline • Reconnecting…');
      updateSendButtonState();
      scheduleReconnect();
    };

    ws.onerror = function () {
      if (ws) ws.close();
    };
  }

  function scheduleReconnect() {
    clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(function () {
      connectWebSocket();
    }, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 1.5, 8000);
  }

  function updateConnectionStatus(state, label) {
    statusDot.className = 'status-dot status-' + state;
    statusLabel.textContent = label;
  }

  function handleSocketMessage(data) {
    if (!data || !data.type) return;

    switch (data.type) {
      case 'WELCOME': {
        if (data.mode) serverMode = data.mode;
        if (bannerMode) bannerMode.textContent = serverMode.toUpperCase();
        if (data.maxUploadBytes) {
          maxUploadBytes = data.maxUploadBytes;
          if (bannerMaxUpload) bannerMaxUpload.textContent = formatBytes(maxUploadBytes);
        }
        const lobbyMap = new Map();
        if (Array.isArray(data.messages)) {
          data.messages.forEach(function (m) { lobbyMap.set(m.id, m); });
        }
        messagesByRoom.set(LOBBY_ID, lobbyMap);

        unreadCounts.clear();
        if (data.unread && typeof data.unread === 'object') {
          Object.keys(data.unread).forEach(function (rId) {
            if (rId !== activeRoomId) unreadCounts.set(rId, data.unread[rId]);
          });
        }

        if (Array.isArray(data.peers)) updatePeerRoster(data.peers);

        if (activeRoomId === LOBBY_ID) {
          renderRoomMessages(LOBBY_ID);
          sendMarkRead(LOBBY_ID);
        } else {
          fetchRoomHistory(activeRoomId);
        }
        break;
      }

      case 'HISTORY': {
        const rId = data.roomId || LOBBY_ID;
        const map = new Map();
        if (Array.isArray(data.messages)) {
          data.messages.forEach(function (m) { map.set(m.id, m); });
        }
        messagesByRoom.set(rId, map);
        if (rId === activeRoomId) renderRoomMessages(rId);
        break;
      }

      case 'MESSAGE_CREATED':
      case 'MESSAGE_ACCEPTED':
      case 'PEER_MESSAGE': {
        const msg = data.message;
        if (!msg || !msg.id) return;
        const rId = data.roomId || msg.roomId || LOBBY_ID;
        let roomMap = messagesByRoom.get(rId);
        if (!roomMap) {
          roomMap = new Map();
          messagesByRoom.set(rId, roomMap);
        }
        if (roomMap.has(msg.id)) {
          updateMessageStatus(msg.id, msg.status, msg.retryCount);
          return;
        }
        roomMap.set(msg.id, msg);

        if (rId === activeRoomId) {
          appendMessageElement(msg);
          if (msg.senderId !== currentUserId) {
            sendMarkRead(rId);
          }
        } else if (msg.senderId !== currentUserId && msg.sender !== 'system') {
          unreadCounts.set(rId, (unreadCounts.get(rId) || 0) + 1);
          updateUnreadBadges();
          showToast((msg.peerName || 'New message') + ': ' + (msg.content || 'Sent an attachment'));
        }
        break;
      }

      case 'STATUS_UPDATED':
        if (data.messageId && data.status) {
          updateMessageStatus(data.messageId, data.status, data.retryCount);
        }
        break;

      case 'ROSTER_UPDATED':
        if (Array.isArray(data.peers)) {
          updatePeerRoster(data.peers);
        }
        break;

      case 'TYPING':
        handleTypingEvent(data);
        break;

      case 'MEDIA_EXPIRED':
        if (data.fileId) {
          markMediaExpired(data.fileId);
        }
        break;

      case 'TELEMETRY':
        if (data.telemetry) handleTelemetry(data.telemetry);
        break;

      case 'CLEAR_HISTORY': {
        const rId = data.roomId || activeRoomId;
        messagesByRoom.set(rId, new Map());
        if (rId === activeRoomId) {
          renderRoomMessages(rId);
        }
        break;
      }

      case 'SYSTEM_STATUS':
        if (data.localUdpPort && bannerUdpPort) bannerUdpPort.textContent = data.localUdpPort;
        if (data.mode && bannerMode) bannerMode.textContent = data.mode.toUpperCase();
        if (bannerGateway) bannerGateway.textContent = 'HTTP & WS (' + window.location.host + ')';
        if (data.maxUploadBytes) {
          maxUploadBytes = data.maxUploadBytes;
          if (bannerMaxUpload) bannerMaxUpload.textContent = formatBytes(maxUploadBytes);
        }
        break;

      case 'ERROR':
        if (data.message) showToast(data.message, 'error');
        break;
    }
  }

  function handleTelemetry(t) {
    if (t.direction === 'OUT') telemetrySent++;
    else telemetryRecv++;
    if (t.latencyMs > 0) lastLatency = t.latencyMs;

    if (telemetrySummary) {
      telemetrySummary.textContent = 'Sent: ' + telemetrySent + ' | Recv: ' + telemetryRecv + ' | RTT: ' + (lastLatency !== null ? lastLatency + 'ms' : '--');
    }
    if (!telemetryTbody) return;

    const emptyRow = telemetryTbody.querySelector('.telemetry-empty');
    if (emptyRow) emptyRow.remove();

    const row = document.createElement('tr');
    const cells = [
      { text: formatTimeShort(t.timestamp) },
      { text: t.direction, cls: t.direction === 'OUT' ? 'telemetry-dir-out' : 'telemetry-dir-in' },
      { text: t.type },
      { text: String(t.seq) },
      { text: String(t.ack) },
      { text: t.flags, cls: t.flags === 'RETRANSMIT' ? 'telemetry-flag-retransmit' : '' },
      { text: t.checksum },
      { text: t.length + 'B' }
    ];
    cells.forEach(function (c) {
      const td = document.createElement('td');
      td.textContent = c.text;
      if (c.cls) td.className = c.cls;
      row.appendChild(td);
    });

    telemetryTbody.insertBefore(row, telemetryTbody.firstChild);
    while (telemetryTbody.children.length > 40) {
      telemetryTbody.removeChild(telemetryTbody.lastChild);
    }
  }

  function loadStatusFallback() {
    fetch('/api/status')
      .then(function (res) { return res.json(); })
      .then(function (data) {
        if (bannerGateway) bannerGateway.textContent = 'HTTP & WS (' + window.location.host + ')';
        if (data.maxUploadBytes) {
          maxUploadBytes = data.maxUploadBytes;
          if (bannerMaxUpload) bannerMaxUpload.textContent = formatBytes(maxUploadBytes);
        }
      })
      .catch(function () {});
  }

  function handleCommandAutocomplete() {
    const val = messageInput.value;
    if (val.startsWith('/')) {
      const q = val.toLowerCase();
      const matched = COMMANDS.filter(function (c) {
        return c.cmd.toLowerCase().startsWith(q) || c.name.toLowerCase().includes(q);
      });
      if (matched.length > 0) {
        commandPaletteList.innerHTML = '';
        matched.forEach(function (c, idx) {
          const item = document.createElement('div');
          item.className = 'command-item' + (idx === 0 ? ' selected' : '');
          item.dataset.cmd = c.cmd;

          const nameSpan = document.createElement('span');
          nameSpan.className = 'command-name';
          nameSpan.textContent = c.name;
          const descSpan = document.createElement('span');
          descSpan.className = 'command-desc';
          descSpan.textContent = c.desc;

          item.appendChild(nameSpan);
          item.appendChild(descSpan);
          item.addEventListener('click', function () { selectCommand(c.cmd); });
          commandPaletteList.appendChild(item);
        });
        commandPalette.classList.remove('hidden');
        return;
      }
    }
    hideCommandPalette();
  }

  function hideCommandPalette() {
    commandPalette.classList.add('hidden');
  }

  function selectCommand(cmd) {
    messageInput.value = cmd;
    hideCommandPalette();
    messageInput.focus();
    autoResizeTextarea();
    updateSendButtonState();
  }

  function submitCommandDirect(cmdText) {
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      showToast('Not connected to server', 'error');
      return;
    }
    ws.send(JSON.stringify({
      action: 'SEND_MESSAGE',
      roomId: activeRoomId,
      senderId: currentUserId,
      senderName: currentUserName,
      senderColor: currentUserColor,
      content: cmdText
    }));
  }

  function autoResizeTextarea() {
    messageInput.style.height = 'auto';
    messageInput.style.height = Math.min(messageInput.scrollHeight, 110) + 'px';
  }

  function updateSendButtonState() {
    const hasText = messageInput.value.trim().length > 0;
    const isConnected = ws && ws.readyState === WebSocket.OPEN;
    sendBtn.disabled = isUploading || !isConnected || (!hasText && !pendingFile);
  }

  async function sendMessage() {
    const text = messageInput.value.trim();
    if (!ws || ws.readyState !== WebSocket.OPEN || isUploading) return;
    if (!text && !pendingFile) return;

    if (!pendingFile && text.startsWith('/name ')) {
      const newName = text.slice(6).trim().slice(0, 24);
      if (newName) {
        currentUserName = newName;
        localStorage.setItem('nexus_user_name', currentUserName);
        updateSelfAvatars();
        sendProfileUpdate('SET_PROFILE');
        showToast('Display name updated to ' + newName, 'success');
      }
      messageInput.value = '';
      autoResizeTextarea();
      updateSendButtonState();
      return;
    }

    let attachmentMeta = null;
    if (pendingFile) {
      isUploading = true;
      updateSendButtonState();
      try {
        const ttl = parseInt(attachmentTtlSelect.value, 10) || 0;
        attachmentMeta = await uploadPendingFile(pendingFile, ttl);
      } catch (err) {
        isUploading = false;
        uploadProgress.classList.add('hidden');
        updateSendButtonState();
        showToast(err.message || 'File upload failed', 'error');
        return;
      }
      isUploading = false;
      clearPendingAttachment();
    }

    const payload = {
      action: 'SEND_MESSAGE',
      roomId: activeRoomId,
      senderId: currentUserId,
      senderName: currentUserName,
      senderColor: currentUserColor,
      content: text
    };
    if (attachmentMeta) {
      payload.attachment = attachmentMeta;
    }

    ws.send(JSON.stringify(payload));
    ws.send(JSON.stringify({ action: 'TYPING', roomId: activeRoomId, isTyping: false }));

    messageInput.value = '';
    autoResizeTextarea();
    updateSendButtonState();
    messageInput.focus();
  }

  function renderRoomMessages(roomId) {
    messagesList.innerHTML = '';
    lastRenderedDateKey = null;
    const roomMap = messagesByRoom.get(roomId);
    if (!roomMap || roomMap.size === 0) {
      emptyState.style.display = 'flex';
      return;
    }
    emptyState.style.display = 'none';
    const sorted = Array.from(roomMap.values()).sort(function (a, b) {
      return (a.timestamp || 0) - (b.timestamp || 0);
    });
    sorted.forEach(function (msg) {
      appendMessageElement(msg, true);
    });
    scrollToBottom();
  }

  function appendMessageElement(msg, skipScroll) {
    if (!msg || !msg.id) return;
    emptyState.style.display = 'none';

    const dateKey = formatDateKey(msg.timestamp);
    if (dateKey && dateKey !== lastRenderedDateKey) {
      lastRenderedDateKey = dateKey;
      const divider = document.createElement('div');
      divider.className = 'date-divider';
      const label = document.createElement('span');
      label.textContent = dateKey;
      divider.appendChild(label);
      messagesList.appendChild(divider);
    }

    const group = document.createElement('div');
    group.id = 'msg-' + msg.id;

    const isSelf = msg.senderId && msg.senderId === currentUserId;

    if (msg.messageType === 'SYSTEM' || msg.sender === 'system') {
      group.className = 'message-group system-group';
      const bubble = document.createElement('div');
      bubble.className = 'message-bubble';
      bubble.textContent = msg.content;
      group.appendChild(bubble);
    } else if (isSelf) {
      group.className = 'message-group outgoing';
      group.appendChild(buildMessageBubble(msg));

      const meta = document.createElement('div');
      meta.className = 'message-meta';
      const timeSpan = document.createElement('span');
      timeSpan.textContent = formatTimestamp(msg.timestamp);
      const statusSpan = document.createElement('span');
      statusSpan.className = 'message-status';
      statusSpan.id = 'status-' + msg.id;
      applyStatusText(statusSpan, msg.status, msg.retryCount);
      meta.appendChild(timeSpan);
      meta.appendChild(statusSpan);
      group.appendChild(meta);
    } else {
      group.className = 'message-group incoming';
      const row = document.createElement('div');
      row.className = 'message-incoming-row';

      const avatar = document.createElement('div');
      avatar.className = 'message-sender-avatar';
      avatar.style.backgroundColor = msg.peerColor || '#8E8E93';
      avatar.textContent = getInitials(msg.peerName || 'Peer');
      row.appendChild(avatar);

      const body = document.createElement('div');
      body.className = 'message-incoming-body';

      const peerHeader = document.createElement('div');
      peerHeader.className = 'message-peer-header';
      const badge = document.createElement('span');
      badge.className = 'message-peer-badge';
      badge.style.color = msg.peerColor || '#6E6E73';
      badge.textContent = msg.peerName || 'Guest';
      peerHeader.appendChild(badge);
      body.appendChild(peerHeader);

      body.appendChild(buildMessageBubble(msg));

      const meta = document.createElement('div');
      meta.className = 'message-meta';
      const timeSpan = document.createElement('span');
      timeSpan.textContent = formatTimestamp(msg.timestamp);
      meta.appendChild(timeSpan);
      body.appendChild(meta);

      row.appendChild(body);
      group.appendChild(row);
    }

    messagesList.appendChild(group);
    if (!skipScroll) scrollToBottom();
  }

  function buildMessageBubble(msg) {
    const bubble = document.createElement('div');
    const att = msg.attachment;

    if (att) {
      bubble.className = 'message-bubble message-bubble-media';
      if (att.isImage) {
        bubble.appendChild(buildImageCard(att));
      } else {
        bubble.appendChild(buildFileCard(att));
      }
      if (msg.content && msg.content.trim()) {
        const cap = document.createElement('div');
        cap.className = 'message-media-caption';
        cap.textContent = msg.content;
        bubble.appendChild(cap);
      }
    } else if (msg.messageType === 'IMAGE' && msg.mediaData) {
      bubble.className = 'message-bubble message-bubble-media';
      bubble.appendChild(buildImageCard({
        fileId: msg.id,
        url: msg.mediaData,
        name: 'nexus-image.png',
        isImage: true,
        ttlSeconds: msg.ttlSeconds || 0,
        expiresAt: msg.ttlSeconds > 0 ? Date.now() + msg.ttlSeconds * 1000 : 0,
        expired: false
      }));
    } else {
      bubble.className = 'message-bubble';
      bubble.textContent = msg.content;
    }
    return bubble;
  }

  function buildImageCard(att) {
    const card = document.createElement('div');
    card.className = 'photo-card';
    card.dataset.fileId = att.fileId || '';

    const isAlreadyExpired = att.expired || (att.expiresAt > 0 && Date.now() >= att.expiresAt);
    if (isAlreadyExpired || !att.url) {
      const notice = document.createElement('div');
      notice.className = 'photo-expired-notice';
      notice.textContent = 'Photo expired and deleted';
      card.appendChild(notice);
      return card;
    }

    const img = document.createElement('img');
    img.src = att.url;
    img.alt = att.name || 'Shared photo';
    img.loading = 'lazy';
    img.addEventListener('click', function () {
      lightboxImg.src = att.url;
      lightboxCaption.textContent = att.name || 'Shared photo';
      lightboxDownload.href = att.url;
      lightboxDownload.download = att.name || 'image';
      lightboxDialog.showModal();
    });
    card.appendChild(img);

    if (att.expiresAt > 0) {
      const badge = document.createElement('div');
      badge.className = 'photo-ttl-badge';
      card.appendChild(badge);

      const updateCountdown = function () {
        const left = Math.ceil((att.expiresAt - Date.now()) / 1000);
        if (left <= 0) {
          clearInterval(timer);
          markMediaExpired(att.fileId);
        } else {
          badge.textContent = left + 's';
        }
      };
      const timer = setInterval(updateCountdown, 1000);
      updateCountdown();
    }

    return card;
  }

  function buildFileCard(att) {
    const card = document.createElement('a');
    card.className = 'file-card';
    card.dataset.fileId = att.fileId || '';
    card.href = att.url || '#';
    card.download = att.name || 'file';

    const icon = document.createElement('div');
    icon.className = 'file-card-icon';
    const ext = (att.name && att.name.includes('.')) ? att.name.split('.').pop().slice(0, 4).toUpperCase() : 'FILE';
    icon.textContent = ext;

    const meta = document.createElement('div');
    meta.className = 'file-card-meta';
    const nameEl = document.createElement('div');
    nameEl.className = 'file-card-name';
    nameEl.textContent = att.name || 'Attachment';
    const sizeEl = document.createElement('div');
    sizeEl.className = 'file-card-size';
    sizeEl.textContent = formatBytes(att.size) + ' • Tap to download';
    meta.appendChild(nameEl);
    meta.appendChild(sizeEl);

    card.appendChild(icon);
    card.appendChild(meta);
    return card;
  }

  function markMediaExpired(fileId) {
    messagesByRoom.forEach(function (map) {
      map.forEach(function (msg) {
        if (msg.attachment && msg.attachment.fileId === fileId) {
          msg.attachment.expired = true;
          msg.attachment.url = null;
        }
      });
    });
    document.querySelectorAll('[data-file-id="' + CSS.escape(fileId) + '"]').forEach(function (el) {
      el.innerHTML = '';
      const notice = document.createElement('div');
      notice.className = 'photo-expired-notice';
      notice.textContent = 'Photo expired and deleted';
      el.appendChild(notice);
    });
  }

  function updateMessageStatus(id, status, retryCount) {
    messagesByRoom.forEach(function (map) {
      const m = map.get(id);
      if (m) {
        m.status = status;
        if (typeof retryCount === 'number') m.retryCount = retryCount;
      }
    });
    const el = document.getElementById('status-' + id);
    if (el) applyStatusText(el, status, retryCount);
  }

  function applyStatusText(el, status, retryCount) {
    const retries = retryCount || 0;
    el.className = 'message-status';
    switch (status) {
      case 'GATEWAY_ACCEPTED':
      case 'NEXUS_SUBMITTED':
        el.textContent = 'Sending…';
        break;
      case 'UDP_SENT':
        el.textContent = 'UDP Sent';
        break;
      case 'RETRANSMITTING':
        el.textContent = 'Retrying (' + retries + '/4)…';
        el.classList.add('status-retransmitting');
        break;
      case 'PEER_ACKNOWLEDGED':
        el.textContent = retries > 0 ? 'Sent (retry ' + retries + ')' : 'Sent';
        break;
      case 'DELIVERED_TO_APP':
        el.textContent = 'Delivered';
        break;
      case 'FAILED':
        el.textContent = 'Failed';
        el.classList.add('status-failed');
        break;
      default:
        el.textContent = '';
    }
  }

  function formatDateKey(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    const today = new Date();
    if (d.toDateString() === today.toDateString()) return 'Today';
    const yesterday = new Date(today.getTime() - 86400000);
    if (d.toDateString() === yesterday.toDateString()) return 'Yesterday';
    return d.toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric' });
  }

  function formatTimestamp(ts) {
    if (!ts) return '';
    return new Date(ts).toLocaleTimeString(undefined, { hour: 'numeric', minute: '2-digit' });
  }

  function formatTimeShort(ts) {
    if (!ts) return '';
    const d = new Date(ts);
    const pad = function (n) { return n < 10 ? '0' + n : String(n); };
    return pad(d.getMinutes()) + ':' + pad(d.getSeconds()) + '.' + String(d.getMilliseconds()).padStart(3, '0');
  }

  function scrollToBottom() {
    conversationContainer.scrollTop = conversationContainer.scrollHeight;
  }

  init();
})();
