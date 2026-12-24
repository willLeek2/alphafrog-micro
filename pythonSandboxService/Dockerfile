FROM python:3.13-slim

WORKDIR /app

COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r requirements.txt

COPY app /app/app
# 平台 04：云沙箱里要上传的平台脚本除 app/ 下的七个模块外，还有运行镜像里的金融计算包；
# 服务镜像带上同一份源码，执行器按两层结构上传到 /opt/alphafrog/sandbox-platform。
COPY runtime/src/alphafrog_finance /app/runtime/src/alphafrog_finance

ENV PYTHONUNBUFFERED=1

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8095", "--no-access-log"]
