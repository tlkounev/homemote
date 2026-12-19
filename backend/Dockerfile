FROM python:3.12-slim

# adb – instalace pomocníka na TV a psaní přes ADB.
# amd64: oficiální Android platform-tools od Googlu (jen x86_64); arm64: balíček adb z Debianu.
ARG TARGETARCH
RUN if [ "$TARGETARCH" = "arm64" ]; then \
      apt-get update -qq && apt-get install -y -qq --no-install-recommends adb && rm -rf /var/lib/apt/lists/*; \
    else \
      python -c "import io, urllib.request, zipfile; zipfile.ZipFile(io.BytesIO(urllib.request.urlopen('https://dl.google.com/android/repository/platform-tools-latest-linux.zip').read())).extractall('/opt')" \
      && chmod +x /opt/platform-tools/adb; \
    fi \
 && PATH="/opt/platform-tools:$PATH" adb version
ENV PATH="/opt/platform-tools:${PATH}"

WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app ./app
COPY android ./android
# Hotová APK (pomocník, aplikace pro telefon) – v CI je sem nakopíruje workflow release.yml.
# Při lokálním sestavení je složka prázdná a backend si APK sestaví sám při startu (doinstaluje JDK).
COPY apk-dist/ /opt/homemote/apk/

# /data: stav, certifikát pro párování, ADB klíče (HOME); bez hotových APK v image i sestavená APK + klíče (keys/)
ENV DATA_DIR=/data HOME=/data/home PORT=888 PYTHONUNBUFFERED=1
VOLUME /data
EXPOSE 888
CMD ["python", "-m", "app.main"]
