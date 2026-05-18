import os
import subprocess

proto_dir = os.path.join(os.path.dirname(__file__), "..", "proto")
python_out = os.path.dirname(__file__)

os.makedirs(python_out, exist_ok=True)

command = [
    "python", "-m", "grpc_tools.protoc",
    f"-I{proto_dir}",
    f"--python_out={python_out}",
    f"--grpc_python_out={python_out}",
    os.path.join(proto_dir, "trace_service.proto")
]

print("Running:", " ".join(command))
subprocess.run(command, check=True)
print("gRPC code generated successfully!")
