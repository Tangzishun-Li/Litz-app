FROM python:3.12-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /opt/litz
COPY requirements.txt .
RUN pip install --no-cache-dir --only-binary=:all: -r requirements.txt \
 && groupadd --gid 10001 litz \
 && useradd --uid 10001 -g litz --no-create-home --shell /usr/sbin/nologin litz \
 && install -o litz -g litz -m 0700 -d /data /node
COPY *.py ./
USER 10001:10001
# Validate the allowlisted runtime tree before a test mount can hide a missing module.
RUN python -B -c "import gateway, monitor_node, manage, desktop_catalog"
EXPOSE 17841
CMD ["gunicorn","--bind","0.0.0.0:17841","--workers","1","--threads","6","--worker-class","gthread","--timeout","120","--umask","63","gateway:create()"]
