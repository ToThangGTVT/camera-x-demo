# RGB Camera

Ứng dụng Android viết bằng Kotlin, hỗ trợ Android 9 (API 28) trở lên. CameraX 1.6.2 liệt kê camera và xử lý quay thường. App tra dải FPS của phiên CameraX theo tổ hợp xem trước và quay video ở độ phân giải đã chọn.

Ở chế độ High speed, app tra các cặp độ phân giải và FPS cố định do Camera2 báo, rồi đối chiếu với khả năng mã hóa của điện thoại. Khi có cấu hình phù hợp, camera cấp một surface cho MediaCodec. App giải mã từ cùng luồng để xem trước và dùng MediaMuxer để ghi MP4 theo mốc thời gian gốc. Nếu không tìm được cấu hình Camera2 phù hợp, app tra các cấu hình High speed do CameraX công bố.

App nhận diện ống kính sau chính theo thông tin camera Android công bố. Khi camera sau logic có một camera vật lý cũng mở được độc lập và có cùng hướng, góc xoay cảm biến và tiêu cự, app dùng camera vật lý đó cho ống kính chính. Việc dò camera và FPS áp dụng chung cho các model điện thoại.

## Sử dụng

1. Mở **RGB Camera** và cấp quyền camera. Chọn camera, chế độ, độ phân giải và **FPS quay**. Mức dạng `14–30 FPS` cho phép tốc độ thay đổi trong khoảng đó.
2. Mục **Màu trực tiếp** hiển thị phần trăm pixel đỏ, xanh lá, xanh dương và màu khác trước và trong lúc quay. Chọn giới hạn 5, 10, 15 hoặc 30 khung mỗi giây, hoặc tắt phân tích. Dòng bên dưới cho biết tốc độ phân tích thực tế.
3. Bấm **Quay**, rồi bấm **Dừng**. App ghi MP4 SDR im lặng vào **Clip đã quay**. Bấm **Lưu MP4** ngay trên màn hình quay để chọn thư mục và xuất clip mới nhất. Màn hình xem trước và phép đo màu tiếp tục sau khi lưu clip.
4. Trong **Clip đã quay**, mở một clip để xem lại từng khung hình hoặc chọn **Mở MP4…** để đọc video có sẵn. Dùng **Lưu ảnh** để xuất khung đang xem dưới dạng JPEG, **Lưu CSV** để xuất kết quả theo từng khung hình đã ghi và **Lưu MP4** để tạo bản sao video ở thư mục bạn chọn.

## Cách tính màu

Phép đo trực tiếp lấy mẫu hình xem trước ở kích thước cạnh dài khoảng 320 pixel để giảm tải. Khi xem lại một clip, app giải mã theo chỉ số khung hình và xét toàn bộ pixel trong mỗi ảnh đã giải mã. Một pixel được xếp vào nhóm đỏ, xanh lá hoặc xanh dương khi sắc độ HSV nằm trong khoảng ±30° quanh 0°, 120° hoặc 240°, độ bão hòa ít nhất 25% và độ sáng HSV ít nhất 16%. Các pixel còn lại được tính vào **Khác**. Mỗi tỷ lệ là số pixel trong nhóm chia cho tổng số pixel của ảnh, nhân 100.

CSV dùng dấu phẩy để phân cách cột và dấu chấm thập phân. `frame` bắt đầu từ 1. `pts_ms` là thời điểm trình chiếu trong video, tính bằng mili giây. Cột này được để trống nếu Android báo số mẫu video khác số ảnh giải mã.

## Build

Mở thư mục dự án trong Android Studio với JDK 17 trở lên và Android SDK 36, hoặc chạy lệnh sau từ thư mục dự án. Dùng `ANDROID_HOME` hoặc cấu hình SDK trong Android Studio để Gradle tìm SDK.

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Tài liệu tham khảo [Quay video bằng CameraX](https://developer.android.com/media/camera/camerax/video-capture) và [phiên High speed của Camera2](https://developer.android.com/reference/android/hardware/camera2/CameraConstrainedHighSpeedCaptureSession).

## OPPO CPH2825

Ở chế độ High speed, RGB Camera mở camera vật lý tương ứng với ống kính chính và đưa một luồng vào bộ mã hóa HEVC trên điện thoại. Xem trước và đo màu nhận hình từ chính luồng đó. FPS trên màn hình chọn là giá trị yêu cầu. FPS trong màn hình xem lại được tính từ khung hình và mốc thời gian trong MP4.

Khi đổi từ quay thường sang High speed, app chờ phiên camera cũ đóng trước khi mở phiên mới. Nếu ColorOS ngắt phiên camera, app thử lại một lần. Nút **Mở lại camera** sẽ mở lại ngay trong RGB Camera khi máy cho phép.

Thử nghiệm ở 1080p, chế độ 120 FPS, với phân tích đặt 30 FPS ghi được 504 khung hình trong 4,340 giây (116,1 FPS trung bình). Phân tích trực tiếp đạt khoảng 22–26 khung/giây trong lúc quay. Với mức đặt 10 FPS, phép đo chạy khoảng 9–10 khung/giây. MP4 xuất từ màn hình xem lại khớp từng byte với clip gốc.

Bản 1.3 chỉ tích hợp đường quay trong RGB Camera. Clip thử ở chế độ quay thường 1080p/30 trên CPH2825 có 64 khung hình, thời lượng 2,130 giây. Đã đo được khoảng 27 khung/giây trong lúc quay. File MP4 đã xuất có 5.336.202 byte, trùng mã SHA-256 với bản gốc.

Bản 1.4 dùng camera vật lý công khai tương ứng cho ống kính sau chính trên CPH2825 ở cả hai chế độ quay và nhớ camera đã chọn. Khi cấu hình mở mà khung hình không về, app thử mở lại một lần và hiện nút **Mở lại camera** nếu vẫn lỗi. Quay thường có thêm mức FPS **Tự động**. Clip thử trực tiếp bằng camera sau ở 1080p/30 có 94 khung hình giải mã được trong 3,131 giây. Phép đo trực tiếp đạt khoảng 26 khung mỗi giây trong lúc quay.

Trên cùng máy, chuyển từ quay thường sang High speed và quay trực tiếp ở 1080p với mức đặt 120 FPS tạo clip 442 khung trong 3,809 giây (116,1 FPS trung bình). Phép đo màu chạy khoảng 23–26 khung/giây trong lúc quay.

Bản 1.5 dò camera và cấu hình FPS lúc chạy. Trên CPH2825, app tự nhận camera sau chính và ghi hai clip 1080p. Clip quay thường ở mức 30 FPS có 122 khung trong 4,064 giây. Clip High speed ở mức 120 FPS có 613 khung trong 5,251 giây (116,7 FPS trung bình). Khi đặt phân tích màu ở 30 khung/giây, phép đo trực tiếp trong lúc ghi chạy khoảng 22–25 khung/giây ở chế độ thường và 23–26 khung/giây ở High speed.
