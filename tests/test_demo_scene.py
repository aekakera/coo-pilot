import json
import random
from datetime import UTC, datetime

from fastapi.testclient import TestClient

from backend.drive_copilot import ai
from backend.drive_copilot.demo_scene import SceneRun
from backend.drive_copilot.main import create_app
from backend.drive_copilot.preview import DemoAccess


def test_random_offers_and_default_sixty_second_trip_follow_scene_clock():
    now = [0]
    scene = SceneRun(clock=lambda: now[0], rng=random.Random(1))
    scene.start()
    assert scene.project(20)['offers'] == []
    now[0] = 10
    ready = scene.project(20)
    assert ready['offers'] and ready['speech'] == []
    assert all(offer['price'] > offer['profit'] for offer in ready['offers'])
    assert all('at_s' not in offer for offer in ready['offers'])
    order = ready['offers'][0]
    scene.accept(order['order_id'], 20)
    assert scene.project(20)['trip']['remaining_s'] == 60
    now[0] = 69
    assert scene.project(20)['trip']['remaining_s'] == 1
    now[0] = 70
    state = scene.project(20)
    assert state['trip'] is None
    assert state['completed'] == 1 and state['earnings'] == order['price']
    assert scene.project(20)['earnings'] == order['price']


def test_scene_live_edits_authorize_speech_and_keep_archived_logs_separate(tmp_path, monkeypatch):
    async def speak(text, lang):
        return b'wave'

    monkeypatch.setattr(ai, 'synthesize', speak)
    preview = DemoAccess(create_app(tmp_path / 'scene.sqlite', demo_only=True), code=None)
    url = 'https://demo.test'
    with TestClient(preview, base_url=url) as editor, TestClient(preview, base_url=url) as visitor:
        editor.get('/api/state').raise_for_status()
        visitor.get('/api/state').raise_for_status()
        before = editor.get('/api/log.csv').text
        initial = editor.get('/api/scene/editor').json()
        config = initial['config']
        config['automatic_replies'] = True
        config['orders'][0].update(at_s=0, price=575)
        data = {'revision': initial['revision'], 'config': config}
        applied = editor.post('/api/scene/editor', json=data).json()
        assert applied['revision'] == 1
        changes = json.loads(applied['prompt'].split('\n\n', 1)[1])
        assert changes['orders[1].price'] == {'было': 540, 'стало': 575}
        assert changes['orders[1].at_s']['стало'] == 0
        assert editor.post('/api/scene/editor', json=data).status_code == 409
        started = editor.post('/api/scene/start', json={}).json()
        assert started['offers'][0]['price'] == 575 and started['running']
        automatic = started['speech'][0]
        assert visitor.get('/api/scene').json()['running'] is False
        assert visitor.post('/api/tts', json={'text': automatic['text']}).status_code == 404
        assert editor.post('/api/tts', json={'text': automatic['text']}).content == b'wave'
        marking = {'real_ts': datetime.now(UTC).isoformat()}
        path = f"/api/speech/{automatic['id']}/start"
        assert editor.post(path, json=marking).json()['recorded']
        assert not editor.post(path, json=marking).json()['recorded']

        config['orders'][0]['price'] = 595
        changed = editor.post('/api/scene/editor', json={'revision': 1, 'config': config}).json()
        order = changed['scene']['offers'][0]
        assert order['price'] == 595 and order['order_id'] == started['offers'][0]['order_id']
        compare = editor.post('/api/scene/command', json={'text': 'Сравни заказы'}).json()
        assert '595 ₽' in compare['text']
        accepted = editor.post('/api/scene/accept', json={'order_id': order['order_id']}).json()
        assert accepted['trip']['remaining_s'] == 60
        assert editor.post('/api/scene/accept', json={'order_id': order['order_id']}).status_code == 409
        assert editor.get('/api/log.csv').text == before
