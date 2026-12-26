FROM python:3.12-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PIP_DISABLE_PIP_VERSION_CHECK=1 LITZ_SYNC_STATE=/data/sync
WORKDIR /opt/litz-sync
COPY requirements.txt .
RUN python -m pip install --no-cache-dir --require-hashes --only-binary=:all: -r requirements.txt \
 && groupadd --gid 10001 litz \
 && useradd --uid 10001 -g litz --no-create-home --shell /usr/sbin/nologin litz \
 && install -o litz -g litz -m 0700 -d /data
COPY relay.py vault.py grants.py gunicorn.conf.py ./
USER 10001:10001
RUN python -B -c "import gunicorn, relay, vault"
CMD ["gunicorn", "--config", "gunicorn.conf.py", "relay:production()"]
