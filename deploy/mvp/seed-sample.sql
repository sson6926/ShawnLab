\set ON_ERROR_STOP on
BEGIN;

CREATE TEMP TABLE shawnlab_demo_author(id uuid NOT NULL) ON COMMIT DROP;
INSERT INTO shawnlab_demo_author
SELECT u.id FROM users u JOIN user_roles ur ON ur.user_id=u.id JOIN roles r ON r.id=ur.role_id
WHERE u.username=:'admin_username' AND u.status='ACTIVE' AND r.name='ADMIN';

DO $check$
BEGIN
    IF (SELECT count(*) FROM shawnlab_demo_author) <> 1 THEN
        RAISE EXCEPTION 'admin_username must identify an active administrator';
    END IF;
END
$check$;

INSERT INTO labs(id, slug, title, description, difficulty, status, created_by)
SELECT '7ac19f74-5568-445b-b095-08db4f5932db', 'terminal-basics', 'Làm quen với terminal',
       'Tạo một tệp văn bản bằng shell.', 'BEGINNER', 'PUBLISHED', id FROM shawnlab_demo_author
ON CONFLICT (id) DO NOTHING;

INSERT INTO lab_versions(id, lab_id, version_number, status, introduction, environment_spec,
                         duration_seconds, published_at, created_by)
SELECT '40387cf8-106f-41ee-94ac-c42febb8911f', '7ac19f74-5568-445b-b095-08db4f5932db', 1, 'PUBLISHED',
       'Mở terminal, thực hiện yêu cầu bên dưới rồi bấm Nộp bài.',
       '{"nodes":[{"name":"workstation","image":"busybox:1.37","cpuMillicores":100,"memoryMiB":64,"command":["sleep","7200"],"terminalEnabled":true,"shell":["/bin/sh"]}]}'::jsonb,
       1800, now(), id FROM shawnlab_demo_author
ON CONFLICT (id) DO NOTHING;

INSERT INTO lab_steps(id, lab_version_id, step_key, title, instruction, hint, position, max_score)
VALUES ('51eb7693-c24b-461d-8c9e-ec782a93a81f', '40387cf8-106f-41ee-94ac-c42febb8911f', 'answer-file',
        'Tạo tệp đáp án', 'Tạo tệp /tmp/shawnlab-answer.txt chứa đúng dòng hello-shawnlab.',
        $$printf '%s\n' hello-shawnlab > /tmp/shawnlab-answer.txt$$, 1, 100)
ON CONFLICT (id) DO NOTHING;

INSERT INTO lab_checks(id, lab_step_id, name, checker_type, configuration, weight, timeout_ms, position)
VALUES ('0c492ac0-21ff-443b-8beb-4090e07f0b44', '51eb7693-c24b-461d-8c9e-ec782a93a81f',
        'Kiểm tra tệp đáp án', 'MVP_ANSWER_FILE', '{}'::jsonb, 100, 3000, 1)
ON CONFLICT (id) DO NOTHING;

COMMIT;
